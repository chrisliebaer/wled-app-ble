package ca.cgagnier.wlednativeandroid.di

import ca.cgagnier.wlednativeandroid.repository.UserPreferencesRepository
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.api.github.GithubApi
import ca.cgagnier.wlednativeandroid.service.api.github.GithubApiEndpoints
import ca.cgagnier.wlednativeandroid.service.api.github.KtorGithubApiEndpoints
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcastReader
import ca.cgagnier.wlednativeandroid.service.ble.BleConnectionFactory
import ca.cgagnier.wlednativeandroid.service.ble.BlePairingGate
import ca.cgagnier.wlednativeandroid.service.ble.BleScanner
import ca.cgagnier.wlednativeandroid.service.ble.BluetoothAvailability
import ca.cgagnier.wlednativeandroid.service.ble.BluetoothPlatformState
import ca.cgagnier.wlednativeandroid.service.ble.GatedBleConnectionFactory
import ca.cgagnier.wlednativeandroid.service.ble.GatedBleScanner
import ca.cgagnier.wlednativeandroid.service.ble.KableBleConnectionFactory
import ca.cgagnier.wlednativeandroid.service.ble.KableBleScanner
import ca.cgagnier.wlednativeandroid.service.ble.PairingGatedBleConnectionFactory
import ca.cgagnier.wlednativeandroid.service.ble.WifiOrBleConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnectionFactory
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketClientFactory
import kotlinx.serialization.json.Json
import org.koin.core.module.Module
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

internal val sharedNetworkModule: Module
    get() = module {
        single<Json> { defaultJson }
        singleOf(::DeviceApiFactory)
        single { WebsocketClientFactory(get(), get(), get(IO_DISPATCHER)) }
        // Wi-Fi first; devices paired over BLE fall back to it when Wi-Fi can't reach them
        single<DeviceConnectionFactory> {
            WifiOrBleConnectionFactory(get<WebsocketClientFactory>(), get<BleConnectionFactory>(), get())
        }
        single<GithubApiEndpoints> { KtorGithubApiEndpoints(get(), ioDispatcher = get(IO_DISPATCHER)) }
        singleOf(::GithubApi)
        // Nothing touches Bluetooth until a scan is collected or a connection is opened, and both only
        // happen while the setting is on and the phone allows it (BluetoothPlatformState is bound per platform)
        single { BluetoothAvailability(get<UserPreferencesRepository>().bluetoothEnabled, get()) }
        single<BleScanner> { GatedBleScanner(KableBleScanner(), get<BluetoothAvailability>().availability) }
        single { BleBroadcastReader(get(), get<BluetoothAvailability>().availability, get()) }
        single { BlePairingGate(isBonded = get<BluetoothPlatformState>()::isBonded) }
        single<BleConnectionFactory> {
            val availability = get<BluetoothAvailability>().availability
            val gated = GatedBleConnectionFactory(KableBleConnectionFactory(), availability)
            PairingGatedBleConnectionFactory(gated, get())
        }
    }
