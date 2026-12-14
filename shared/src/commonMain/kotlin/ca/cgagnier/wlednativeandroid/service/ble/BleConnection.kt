package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A WLED board seen in a Bluetooth scan.
 *
 * @property bleId Android: the board's Bluetooth address. iOS: the peripheral UUID Core Bluetooth assigns
 * (differs per phone). Stored as `Device.bleId` once the board is paired.
 * @property name The advertised name, if any.
 * @property broadcast The board's state, if it sends one.
 * @property macAddress The board's MAC address as in `/json/info`, if it sends one. Anyone can send a false one: only
 *   for display, a device is saved with the address the board reports once paired.
 */
data class BleAdvertisement(
    val bleId: String,
    val name: String?,
    val rssi: Int,
    val broadcast: BleBroadcast? = null,
    val macAddress: String? = null,
)

/** Connection status of one board over BLE. */
enum class BleStatus {
    DISCONNECTED,
    CONNECTING,

    /** Encrypted, subscribed to SI and Request, ready to use. */
    CONNECTED,

    /**
     * The board refused encrypted access: this phone has no bond with it (never paired, or the bond was removed
     * on either side). Pairing again needs the board's 30 s pairing window.
     */
    NOT_PAIRED,
}

/** Finds boards that advertise the WLED BLE service. */
fun interface BleScanner {
    /**
     * Cold flow: scanning runs while it is collected.
     * Emits every advertisement; callers de-duplicate by [BleAdvertisement.bleId].
     *
     * @param isFast Listen all the time instead of now and then, which uses more battery (Android; iOS decides itself).
     */
    fun scan(isFast: Boolean): Flow<BleAdvertisement>
}

/**
 * One BLE link to one board. The board accepts a single connection, so callers should
 * [disconnect] as soon as the link isn't needed (e.g. when Wi-Fi becomes reachable).
 */
interface BleConnection {
    val bleId: String

    val status: StateFlow<BleStatus>

    /**
     * Complete SI messages (`{"state","info"}`), pushed after every change. Ask for the current ones with [request].
     */
    val siMessages: SharedFlow<BleMessage>

    /**
     * Connects, requests [BleProtocol.PREFERRED_MTU] (Android) and subscribes to SI and Request.
     * The first time, subscribing makes the phone pair (the board must be in its pairing window).
     *
     * @return the resulting status: [BleStatus.CONNECTED], [BleStatus.NOT_PAIRED] or [BleStatus.DISCONNECTED].
     */
    suspend fun connect(): BleStatus

    /**
     * Writes a request such as `GET /json/info`, or `POST /json/si` with the body on the next line, and waits for its
     * answer.
     * Requests run one at a time (the board cancels an answer still being sent when a new request arrives).
     *
     * @param timeout Longest wait for the answer, or for the board to accept more of a firmware update.
     * @param onProgress Called during a firmware update (`POST /update`) with the percentage sent.
     * @return the answer, or null on timeout or disconnect.
     */
    suspend fun request(
        data: ByteArray,
        timeout: Duration = DEFAULT_REQUEST_TIMEOUT,
        onProgress: (Int) -> Unit = {},
    ): BleMessage?

    /** [request] for a request without binary content. */
    suspend fun request(line: String, timeout: Duration = DEFAULT_REQUEST_TIMEOUT): BleMessage? =
        request(line.encodeToByteArray(), timeout)

    suspend fun disconnect()

    /** Signal strength of the connected board in dBm, or null when not connected or the read failed. */
    suspend fun rssi(): Int?

    companion object {
        /** About 70 chunks at MTU 23 for a 1.3 KB answer; generous for slow links. */
        val DEFAULT_REQUEST_TIMEOUT: Duration = 10.seconds
    }
}

/** Creates [BleConnection]s; the platform implementation is bound in Koin. */
fun interface BleConnectionFactory {
    fun create(bleId: String, scope: CoroutineScope): BleConnection
}
