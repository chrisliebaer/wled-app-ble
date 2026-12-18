package ca.cgagnier.wlednativeandroid.car

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.api.DeviceApi
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.api.KtorDeviceApi
import ca.cgagnier.wlednativeandroid.service.api.installDeviceHttpClientDefaults
import ca.cgagnier.wlednativeandroid.service.ble.BLE_PAGE_HOST_SUFFIX
import ca.cgagnier.wlednativeandroid.service.ble.BleHttpEngine
import ca.cgagnier.wlednativeandroid.service.ble.blePageUrl
import ca.cgagnier.wlednativeandroid.service.ble.devicePageUrl
import io.ktor.client.HttpClient
import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * Reaches a device for the car the way its page would be loaded ([devicePageUrl]): over Wi-Fi, or over BLE through
 * the app's BLE client, which connects as needed.
 *
 * @param bleClient The app's BLE client ([ca.cgagnier.wlednativeandroid.service.ble.BLE_HTTP_CLIENT]).
 */
internal class CarConnection(
    private val wifiApis: DeviceApiFactory,
    private val bleClient: HttpClient,
    private val json: Json,
    private val connectionManager: DeviceConnectionManager,
) {
    private val bleClients = ConcurrentHashMap<String, HttpClient>()

    /** Runs [request] against the device; null without an answer. */
    suspend fun <T> call(device: Device, request: suspend DeviceApi.() -> T?): T? =
        reach(device.address) { api(device).request() }

    private fun api(device: Device): DeviceApi {
        val mac = device.macAddress
        val state = connectionManager.allDevicesWithState.value.firstOrNull { it.device.macAddress == mac }
        if (devicePageUrl(device, state, displayedUrl = null) != blePageUrl(mac)) return wifiApis.create(device)
        // As BlePageLoader: the engine sends each request to the board it names, and the page's files are shared
        val client = bleClients.getOrPut(mac) {
            bleClient.config {
                installDeviceHttpClientDefaults(json)
                install(
                    createClientPlugin("WledDeviceMac") {
                        onRequest { request, _ -> request.attributes.put(BleHttpEngine.DEVICE_MAC, mac) }
                    },
                )
            }
        }
        return KtorDeviceApi("http://$mac$BLE_PAGE_HOST_SUFFIX", client)
    }
}
