package ca.cgagnier.wlednativeandroid.service.websocket

import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.ble.BleConnection
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.time.Duration

/**
 * Contract representing an active or managed real-time connection to a WLED device.
 */
interface DeviceConnection {
    val status: StateFlow<WebsocketStatus>
    val incomingStateInfo: SharedFlow<DeviceStateInfo>

    /** Connection attempts that failed in a row; back to 0 once connected (or resumed). */
    val failedConnectAttempts: StateFlow<Int> get() = NO_FAILED_ATTEMPTS

    /** How the device is reached right now. */
    val link: StateFlow<ConnectionLink> get() = WIFI_LINK
    fun connect()
    fun pause()
    fun resume()
    fun destroy()
    suspend fun sendState(state: State): Boolean

    /**
     * A BLE scan saw the device's board advertising: it is in range (only a device paired over BLE uses it).
     *
     * @param isBusy Another phone is connected to the board, so this one can't.
     * @param hasWifi Whether the board is connected to a network; null: unknown.
     */
    fun onBleSeenNearby(isBusy: Boolean, hasWifi: Boolean? = null) = Unit

    /** Whether the device is reached another way meanwhile: attempts to connect needn't be as frequent. */
    fun setReachedOtherwise(isReached: Boolean) = Unit

    /** Whether the device may be connected over BLE while Wi-Fi can't reach it; at first it may not. */
    fun setBleWanted(isWanted: Boolean) = Unit

    /** A BLE connection is being made: the board may already report it as a connected phone. */
    val isConnectingOverBle: Boolean get() = false

    /** The board's state and info as it sends them over BLE after every change; nothing without BLE. */
    val bleUpdates: Flow<BleMessage> get() = emptyFlow()

    /**
     * Sends a request such as `GET /json/eff` over BLE and waits for the answer (see [BleConnection.request]).
     *
     * @return the answer, or null when the device isn't connected over BLE right now (always null without BLE).
     */
    suspend fun requestOverBle(
        data: ByteArray,
        timeout: Duration = BleConnection.DEFAULT_REQUEST_TIMEOUT,
        onProgress: (Int) -> Unit = {},
    ): BleMessage? = null
}

/** The way the app talks to a device. */
enum class DeviceTransport {
    WIFI,
    BLE,
}

/**
 * @property transport What the connection uses, or used last while nothing is connected (at first: Wi-Fi).
 * @property bleRssi Signal strength of the BLE link in dBm, while [transport] is [DeviceTransport.BLE].
 * @property needsRePairing The board refused the last BLE connection: the bond was removed on the phone or the
 *   board, so it has to be paired again (in its pairing window).
 */
data class ConnectionLink(
    val transport: DeviceTransport = DeviceTransport.WIFI,
    val bleRssi: Int? = null,
    val needsRePairing: Boolean = false,
)

private val NO_FAILED_ATTEMPTS: StateFlow<Int> = MutableStateFlow(0)
private val WIFI_LINK: StateFlow<ConnectionLink> = MutableStateFlow(ConnectionLink())

/**
 * Factory for creating [DeviceConnection] instances for given devices.
 */
fun interface DeviceConnectionFactory {
    /**
     * @param address The device's network address ("" when not known yet).
     * @param bleId The device's BLE id, when it was paired over BLE.
     * @param preference Whether Wi-Fi or BLE comes first, for a device paired over BLE.
     */
    fun createConnection(
        address: String,
        bleId: String?,
        scope: CoroutineScope,
        preference: ConnectionPreference,
    ): DeviceConnection
}

/**
 * No-op [DeviceConnectionFactory] for unit tests and UI previews that should not perform network I/O.
 */
object NoOpDeviceConnectionFactory : DeviceConnectionFactory {
    override fun createConnection(
        address: String,
        bleId: String?,
        scope: CoroutineScope,
        preference: ConnectionPreference,
    ): DeviceConnection = NoOpDeviceConnection()
}

private class NoOpDeviceConnection : DeviceConnection {
    override val status: StateFlow<WebsocketStatus> = MutableStateFlow(WebsocketStatus.DISCONNECTED)
    override val incomingStateInfo: SharedFlow<DeviceStateInfo> = MutableSharedFlow()
    override fun connect() = Unit
    override fun pause() = Unit
    override fun resume() = Unit
    override fun destroy() = Unit
    override suspend fun sendState(state: State): Boolean = false
}
