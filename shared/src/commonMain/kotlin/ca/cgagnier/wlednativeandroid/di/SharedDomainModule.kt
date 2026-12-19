package ca.cgagnier.wlednativeandroid.di

import ca.cgagnier.wlednativeandroid.domain.AddressValidator
import ca.cgagnier.wlednativeandroid.repository.UserPreferencesRepository
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.DeviceFirstContactService
import ca.cgagnier.wlednativeandroid.service.ble.BLE_HTTP_CLIENT
import ca.cgagnier.wlednativeandroid.service.ble.BLE_HTTP_TIMEOUT
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcastReader
import ca.cgagnier.wlednativeandroid.service.ble.BleStateSender
import ca.cgagnier.wlednativeandroid.service.ble.DevicePairedBleBoardStore
import ca.cgagnier.wlednativeandroid.service.ble.NearbyBleBoards
import ca.cgagnier.wlednativeandroid.service.ble.PairedBleBoardStore
import ca.cgagnier.wlednativeandroid.service.ble.bleHttpClient
import ca.cgagnier.wlednativeandroid.service.ble.isMissingBleDevice
import ca.cgagnier.wlednativeandroid.service.soundsync.SoundSyncDeviceConfigService
import ca.cgagnier.wlednativeandroid.service.update.BleFirmwareSender
import ca.cgagnier.wlednativeandroid.service.update.DeviceUpdateManager
import ca.cgagnier.wlednativeandroid.service.update.ReleaseService
import ca.cgagnier.wlednativeandroid.service.update.UpdateTagResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.core.module.Module
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import org.koin.dsl.onClose

internal val sharedDomainModule: Module
    get() = module {
        singleOf(::AddressValidator)
        single { DeviceFirstContactService(get(), get(), get()) }
        single<PairedBleBoardStore> { DevicePairedBleBoardStore(get(), get()) }
        // At start: it scans for the paired boards whenever the app is in use, also when only the car screen is shown
        // (no phone screen asks for it then)
        single(createdAtStart = true) {
            val connectionManager = get<DeviceConnectionManager>()
            val scope = get<CoroutineScope>()
            NearbyBleBoards(get(), get(), get(), get(), get(), scope) {
                connectionManager.onBleSeenNearby(it.bleId, it.broadcast)
            }.also { boards ->
                scope.launch { boards.watchPairedBoards(connectionManager.isMissingBleDevice) }
            }
        }
        single { ReleaseService(get(), get(), get(IO_DISPATCHER)) }
        singleOf(::DeviceUpdateManager)
        single<UpdateTagResolver> { get<DeviceUpdateManager>() }
        single {
            SoundSyncDeviceConfigService(
                deviceApiFactory = get(),
                ioDispatcher = get(IO_DISPATCHER),
            )
        }
        single {
            DeviceConnectionManager(
                store = get(),
                connectionFactory = get(),
                connectivity = get(),
                updateTagResolver = get(),
                repositoryIdResolver = get(),
                coroutineScope = get(),
                backgroundDispatcher = get(DEFAULT_DISPATCHER),
                ioDispatcher = get(IO_DISPATCHER),
                config = get(),
                connectionPreference = get<UserPreferencesRepository>().activeConnectionPreference,
            )
        } onClose {
            it?.destroy()
        }
        single {
            val preferences = get<UserPreferencesRepository>()
            BleStateSender(
                connectionManager = get(),
                connectionFactory = get(),
                json = get(),
                scope = get(),
                readBroadcast = get<BleBroadcastReader>()::read,
                connectionPreference = { preferences.activeConnectionPreference.first() },
            )
        }
        single(BLE_HTTP_CLIENT) {
            val connectionManager = get<DeviceConnectionManager>()
            bleHttpClient { mac, data, onProgress ->
                connectionManager.requestOverBle(mac, data, BLE_HTTP_TIMEOUT, onProgress)
            }
        } onClose {
            it?.close()
        }
        single {
            val preferences = get<UserPreferencesRepository>()
            BleFirmwareSender(
                client = get(BLE_HTTP_CLIENT),
                update = get(),
                isBleEnabled = { preferences.bluetoothEnabled.first() },
            )
        }
    }
