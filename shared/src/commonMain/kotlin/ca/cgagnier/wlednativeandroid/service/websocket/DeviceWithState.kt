package ca.cgagnier.wlednativeandroid.service.websocket

import ca.cgagnier.wlednativeandroid.model.AP_MODE_MAC_ADDRESS
import ca.cgagnier.wlednativeandroid.model.DEFAULT_WLED_AP_IP
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast

/**
 * Immutable representation of a WLED device combined with its runtime state.
 *
 * All state properties are immutable, making this data class safe for concurrent
 * observation and optimal for Jetpack Compose recomposition diffing.
 *
 * @property device The underlying persistent device entity.
 * @property stateInfo The real-time device state and device information, or null if not yet received.
 * @property websocketStatus The current connection status of the device's WebSocket.
 * @property updateVersionTag The newer release tag available for this device, or null if up to date.
 * @property link How the device is reached (Wi-Fi or BLE, BLE signal, re-pairing needed).
 * @property broadcast What the board last sent to all phones nearby, while it isn't connected but in range.
 * @property connectionPreference Whether the device is reached over Wi-Fi or BLE first, or over BLE only.
 */
data class DeviceWithState(
    val device: Device,
    val stateInfo: DeviceStateInfo? = null,
    val websocketStatus: WebsocketStatus = WebsocketStatus.DISCONNECTED,
    val updateVersionTag: String? = null,
    val link: ConnectionLink = ConnectionLink(),
    val broadcast: BleBroadcast? = null,
    val connectionPreference: ConnectionPreference = ConnectionPreference.PreferWifi,
) {
    /** For Swift, which doesn't get Kotlin's default arguments: a device reached over Wi-Fi. */
    constructor(
        device: Device,
        stateInfo: DeviceStateInfo?,
        websocketStatus: WebsocketStatus,
        updateVersionTag: String?,
    ) : this(device, stateInfo, websocketStatus, updateVersionTag, ConnectionLink())

    val isOnline: Boolean
        get() = websocketStatus == WebsocketStatus.CONNECTED

    /** Not connected, but in range: [state] is current. */
    val isNearby: Boolean
        get() = !isOnline && broadcast != null

    /** In range, but another phone is connected to it over BLE, so this one can't. */
    val isInUseElsewhere: Boolean
        get() = !isOnline && broadcast?.isBusy == true

    /** The device's state as far as known: what it broadcasts while [isNearby], otherwise the last one received. */
    val state: State?
        get() = broadcast?.takeIf { isNearby }?.state ?: stateInfo?.state

    /** The BLE signal in dBm; null when the device isn't reached over BLE or [isNearby]. */
    val bleRssi: Int?
        get() = if (isOnline) link.bleRssi else broadcast?.rssi

    val isAPMode: Boolean
        get() = device.macAddress == AP_MODE_MAC_ADDRESS
}

/**
 * Connection status for a WLED device's WebSocket client.
 */
enum class WebsocketStatus {
    CONNECTED,
    CONNECTING,
    DISCONNECTED,
}

/**
 * Get a DeviceWithState that can be used to represent a temporary WLED device in AP mode.
 */
fun getApModeDeviceWithState(): DeviceWithState = DeviceWithState(
    device = Device(
        macAddress = AP_MODE_MAC_ADDRESS,
        address = DEFAULT_WLED_AP_IP,
    ),
    websocketStatus = WebsocketStatus.CONNECTED,
)
