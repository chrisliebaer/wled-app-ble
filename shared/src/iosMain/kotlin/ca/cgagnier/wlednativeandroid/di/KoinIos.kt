package ca.cgagnier.wlednativeandroid.di

import androidx.datastore.core.DataStore
import ca.cgagnier.wlednativeandroid.domain.AddressValidator
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import ca.cgagnier.wlednativeandroid.repository.DevicesDatabase
import ca.cgagnier.wlednativeandroid.repository.RepositoryDao
import ca.cgagnier.wlednativeandroid.repository.USER_PREFERENCES_DATA_STORE_FILE_NAME
import ca.cgagnier.wlednativeandroid.repository.UserPreferences
import ca.cgagnier.wlednativeandroid.repository.UserPreferencesRepository
import ca.cgagnier.wlednativeandroid.repository.VersionWithAssetsRepository
import ca.cgagnier.wlednativeandroid.repository.createDatabase
import ca.cgagnier.wlednativeandroid.repository.createInMemoryDatabase
import ca.cgagnier.wlednativeandroid.repository.createUserPreferencesDataStore
import ca.cgagnier.wlednativeandroid.repository.documentDirectory
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManagerConfig
import ca.cgagnier.wlednativeandroid.service.DeviceFirstContactService
import ca.cgagnier.wlednativeandroid.service.DeviceStateRequest
import ca.cgagnier.wlednativeandroid.service.IosNetworkConnectivityManager
import ca.cgagnier.wlednativeandroid.service.NetworkConnectivityManager
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.api.createHttpClient
import ca.cgagnier.wlednativeandroid.service.api.github.GithubApi
import ca.cgagnier.wlednativeandroid.service.ble.BLE_HTTP_CLIENT
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcastReader
import ca.cgagnier.wlednativeandroid.service.ble.BleDevicePage
import ca.cgagnier.wlednativeandroid.service.ble.BleFirmwareUpdate
import ca.cgagnier.wlednativeandroid.service.ble.BleStateSender
import ca.cgagnier.wlednativeandroid.service.ble.BleUpdateObserver
import ca.cgagnier.wlednativeandroid.service.ble.BluetoothPlatformState
import ca.cgagnier.wlednativeandroid.service.ble.IosBluetoothPlatformState
import ca.cgagnier.wlednativeandroid.service.ble.NearbyBleBoards
import ca.cgagnier.wlednativeandroid.service.soundsync.SoundSyncDeviceConfigService
import ca.cgagnier.wlednativeandroid.service.update.BleFirmwareSender
import ca.cgagnier.wlednativeandroid.service.update.DeviceUpdateManager
import ca.cgagnier.wlednativeandroid.service.update.ReleaseService
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.NoOpDeviceConnectionFactory
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.first
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.dsl.onClose
import kotlin.random.Random

private object NoOpBleUpdateObserver : BleUpdateObserver {
    override fun onStarted() = Unit
    override fun onFinished(device: Device, isOk: Boolean, answer: String) = Unit
}

internal val iosPlatformModule
    get() = module {
        includes(sharedModules)
        single<DevicesDatabase> { DevicesDatabase.createDatabase() }
        single<DataStore<UserPreferences>> {
            createUserPreferencesDataStore(
                producePath = { (documentDirectory() + "/" + USER_PREFERENCES_DATA_STORE_FILE_NAME).toPath() },
            )
        }
        single<HttpClient> { DeviceApiFactory.createHttpClient(json = get()) } onClose { it?.close() }
        single<NetworkConnectivityManager> { IosNetworkConnectivityManager(get()) }
        single<BluetoothPlatformState> { IosBluetoothPlatformState() }
        // iOS also starts the app in the background, for a widget's button
        single { DeviceConnectionManagerConfig(isPausedAtStart = true) }
        single { BleFirmwareUpdate(scope = get(), observer = get()) }
    }

/**
 * Isolated Koin dependency container for the iOS app.
 *
 * Production uses [KoinContainer.production] with on-disk Room and DataStore persistence.
 * Tests and SwiftUI previews use [KoinContainer.inMemory] to spin up isolated `koinApplication`
 * instances backed by an in-memory [DevicesDatabase] and optional test overrides.
 */
class KoinContainer private constructor(
    private val koinApplication: KoinApplication,
    private val tempPreferencesPath: Path? = null,
) {
    internal val koin: Koin get() = koinApplication.koin

    val database: DevicesDatabase get() = koin.get()
    val deviceRepository: DeviceRepository get() = koin.get()
    val repositoryDao: RepositoryDao get() = koin.get()
    val versionWithAssetsRepository: VersionWithAssetsRepository get() = koin.get()
    val userPreferencesRepository: UserPreferencesRepository get() = koin.get()
    val deviceConnectionManager: DeviceConnectionManager get() = koin.get()
    val deviceFirstContactService: DeviceFirstContactService get() = koin.get()
    val addressValidator: AddressValidator get() = koin.get()
    val releaseService: ReleaseService get() = koin.get()
    val deviceUpdateManager: DeviceUpdateManager get() = koin.get()
    val githubApi: GithubApi get() = koin.get()
    val deviceApiFactory: DeviceApiFactory get() = koin.get()
    val soundSyncDeviceConfigService: SoundSyncDeviceConfigService get() = koin.get()
    val nearbyBleBoards: NearbyBleBoards get() = koin.get()
    val bleFirmwareSender: BleFirmwareSender get() = koin.get()

    /** The page of [device], while it is reached over BLE. */
    fun bleDevicePage(device: Device): BleDevicePage =
        BleDevicePage(device, koin.get(BLE_HTTP_CLIENT), deviceConnectionManager, koin.get())

    /** @param canUseBle False in the widget extension, which has no access to Bluetooth. */
    fun deviceStateRequest(canUseBle: Boolean): DeviceStateRequest {
        val overWifi = DeviceStateRequest.overWifi(deviceApiFactory)
        if (!canUseBle) return DeviceStateRequest(overWifi)
        return DeviceStateRequest(
            sendOverWifi = overWifi,
            readBroadcast = { koin.get<BleBroadcastReader>().read(it) },
            sendOverBle = { device, patch -> koin.get<BleStateSender>().send(device, patch) },
            connectionPreference = { userPreferencesRepository.activeConnectionPreference.first() },
        )
    }

    fun close() {
        koinApplication.close()
        tempPreferencesPath?.let { FileSystem.SYSTEM.delete(it, mustExist = false) }
    }

    companion object {
        /** @param bleUpdateObserver Null where no updates are made (widget extension). */
        fun production(bleUpdateObserver: BleUpdateObserver?): KoinContainer = KoinContainer(
            koinApplication {
                modules(iosPlatformModule, module { bleUpdateObserver?.let { observer -> single { observer } } })
            },
        )

        fun inMemory(
            connectionFactory: DeviceConnectionFactory? = null,
            config: DeviceConnectionManagerConfig? = null,
            deviceApiFactory: DeviceApiFactory? = null,
        ): KoinContainer {
            val tempPath = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "user_prefs_${Random.nextLong()}.json"
            val app = koinApplication {
                modules(
                    iosPlatformModule,
                    module {
                        single<DevicesDatabase> { DevicesDatabase.createInMemoryDatabase() }
                        single<DataStore<UserPreferences>> {
                            createUserPreferencesDataStore(producePath = { tempPath })
                        }
                        single<DeviceConnectionFactory> { connectionFactory ?: NoOpDeviceConnectionFactory }
                        single { config ?: DeviceConnectionManagerConfig() }
                        single<BleUpdateObserver> { NoOpBleUpdateObserver }
                        if (deviceApiFactory != null) {
                            single { deviceApiFactory }
                        }
                    },
                )
            }
            return KoinContainer(app, tempPath)
        }
    }
}
