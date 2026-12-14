package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState

/**
 * Host name ending of device pages loaded over BLE: `<scheme>://<mac>.wled-ble.invalid/`; only the app's web view
 * answers it. `.invalid` never resolves (RFC 6761), so a request the app doesn't answer fails instead of leaving the
 * phone.
 */
const val BLE_PAGE_HOST_SUFFIX = ".wled-ble.invalid"

/**
 * Scheme of the pages loaded over BLE. Android: `http`, because the page's `fetch()` calls refuse other schemes before
 * the app is asked. iOS: an own one, because the app can't answer `http` requests of its web view.
 */
expect val BLE_PAGE_SCHEME: String

/** The page address of a device reached over BLE. */
fun blePageUrl(macAddress: String): String = "$BLE_PAGE_SCHEME://${macAddress.lowercase()}$BLE_PAGE_HOST_SUFFIX/"

/** Whether a request's host belongs to a page loaded over BLE ([blePageUrl]). */
fun isBlePageHost(host: String?): Boolean = host?.endsWith(BLE_PAGE_HOST_SUFFIX, ignoreCase = true) == true

/**
 * The address to load for [device]: [blePageUrl] while it is reached over BLE, otherwise its Wi-Fi address.
 * Changes when the device's connection switches between Wi-Fi and BLE. Always [blePageUrl]
 * with [ConnectionPreference.BluetoothOnly].
 *
 * @param displayedUrl The address loaded now, if any: the device's page stays when the connection is lost.
 */
fun devicePageUrl(device: Device, state: DeviceWithState?, displayedUrl: String?): String {
    val bleUrl = blePageUrl(device.macAddress)
    val wifiUrl = device.getDeviceUrl()
    val isOverBle = when {
        state == null -> false

        state.connectionPreference == ConnectionPreference.BluetoothOnly -> true

        state.isOnline -> state.link.transport == DeviceTransport.BLE

        displayedUrl == bleUrl || displayedUrl == wifiUrl -> displayedUrl == bleUrl

        // Will be connected over BLE for the page
        state.connectionPreference == ConnectionPreference.PreferBluetooth -> !state.isInUseElsewhere

        else -> state.isNearby && !state.isInUseElsewhere
    }
    return if (isOverBle) bleUrl else wifiUrl
}
