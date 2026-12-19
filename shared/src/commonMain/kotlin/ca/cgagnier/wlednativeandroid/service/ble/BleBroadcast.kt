package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.wledapi.Segment
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * The state a board sends to every phone nearby, without a connection (the board's `ble_characteristics.h`).
 *
 * @property isBusy A phone is connected to the board: no other one can connect now.
 * @property brightness When the light is off: the brightness it had before.
 * @property color Red, green and blue of the main segment's first color.
 * @property rssi Signal strength in dBm.
 * @property hasWifi The board is connected to a network, not necessarily the one this phone is on.
 * @property effect The main segment's effect.
 * @property preset The running playlist, else the preset (a playlist is a preset too); 0 when none.
 * @property palette The main segment's palette.
 */
data class BleBroadcast(
    val isOn: Boolean,
    val isBusy: Boolean,
    val brightness: Int,
    val color: List<Int>,
    val rssi: Int,
    val hasWifi: Boolean = false,
    val effect: Int = 0,
    val preset: Int = 0,
    val palette: Int = 0,
) {
    val state: State
        get() = State(
            isOn = isOn,
            brightness = brightness,
            selectedPresetId = preset,
            segment = listOf(Segment(colors = listOf(color), effect = effect, palette = palette)),
        )

    /** This state after the change [patch]. */
    fun with(patch: State): BleBroadcast = copy(isOn = patch.isOn ?: isOn, brightness = patch.brightness ?: brightness)

    companion object {
        const val UNKNOWN_RSSI = -100

        /** The broadcast is the board's manufacturer data under this company ID (Espressif). */
        const val COMPANY_ID = 0x02E5
        private const val FLAG_ON = 0x01
        private const val FLAG_BUSY = 0x02
        private const val FLAG_WIFI = 0x04
        private const val COLOR_START = 2
        private const val EFFECT = 5
        private const val PRESET = 6
        private const val PALETTE = 7
        private const val LENGTH = 8
        private const val MAC_LENGTH = 6

        /** What a board in [state] will broadcast once this phone isn't connected any more. */
        fun of(state: State, rssi: Int): BleBroadcast {
            val segment = state.segment?.firstOrNull()
            return BleBroadcast(
                isOn = state.isOn == true,
                isBusy = false,
                brightness = state.brightness ?: 0,
                color = segment?.colors?.firstOrNull().orEmpty(),
                rssi = rssi,
                effect = segment?.effect ?: 0,
                preset = state.selectedPlaylistId?.takeIf { it > 0 } ?: state.selectedPresetId ?: 0,
                palette = segment?.palette ?: 0,
            )
        }

        /** @return null when [data] isn't a state, e.g. from firmware that doesn't send one. */
        fun parse(data: ByteArray?, rssi: Int): BleBroadcast? {
            if (data == null || data.size < LENGTH) return null
            val bytes = data.map { it.toUByte().toInt() }
            return BleBroadcast(
                isOn = bytes[0] and FLAG_ON != 0,
                isBusy = bytes[0] and FLAG_BUSY != 0,
                brightness = bytes[1],
                color = bytes.subList(COLOR_START, EFFECT),
                rssi = rssi,
                hasWifi = bytes[0] and FLAG_WIFI != 0,
                effect = bytes[EFFECT],
                preset = bytes[PRESET],
                palette = bytes[PALETTE],
            )
        }

        /** The MAC address that follows the state in [data], written as in `/json/info`. */
        fun parseMacAddress(data: ByteArray?): String? =
            data?.takeIf { it.size >= LENGTH + MAC_LENGTH }?.toHexString(LENGTH, LENGTH + MAC_LENGTH)
    }
}

/**
 * Passes on what boards broadcast, and forgets it when no new broadcast arrives: out of range, switched off, or no
 * longer scanning.
 *
 * @param onChange Gets a device's MAC address and its current broadcast, or null when it is forgotten.
 */
internal class BleBroadcasts(
    private val scope: CoroutineScope,
    private val timeProvider: () -> Long,
    private val onChange: (mac: String, broadcast: BleBroadcast?) -> Unit,
) {
    private class Seen(val expiry: Job, val busySince: Long? = null, val disconnectedAt: Long? = null)

    private val lock = SynchronizedObject()
    private val seen = mutableMapOf<String, Seen>()

    /**
     * @param isConnecting This phone is connecting to the board: the board reports a connected phone from the first
     *   moment, so for [OWN_CONNECTION_TIME_MS] that counts as this phone.
     * @return Whether another phone is connected to the board.
     */
    fun onSeen(mac: String, broadcast: BleBroadcast, isConnecting: Boolean): Boolean {
        val now = timeProvider()
        return synchronized(lock) {
            val last = seen[mac]
            last?.expiry?.cancel()
            val busySince = if (broadcast.isBusy) last?.busySince ?: now else null
            val isOwnConnection = (isConnecting && now - (busySince ?: now) < OWN_CONNECTION_TIME_MS) ||
                last?.disconnectedAt?.let { now - it < OWN_DISCONNECTION_TIME_MS } == true
            val current = if (isOwnConnection) broadcast.copy(isBusy = false) else broadcast
            seen[mac] = Seen(expire(mac), busySince, last?.disconnectedAt)
            onChange(mac, current)
            current.isBusy
        }
    }

    /** This phone disconnects from the board: [lastState] is shown until the board broadcasts again. */
    fun onDisconnecting(mac: String, lastState: BleBroadcast) = synchronized(lock) {
        seen[mac]?.expiry?.cancel()
        seen[mac] = Seen(expire(mac), disconnectedAt = timeProvider())
        onChange(mac, lastState)
    }

    private fun expire(mac: String): Job = scope.launch {
        delay(LIFETIME)
        synchronized(lock) { seen.remove(mac) }
        onChange(mac, null)
    }

    private companion object {
        /** Android scans for half a second every five seconds by default, and may miss a board then. */
        val LIFETIME = 20.seconds

        /** As long as a connection attempt may take. */
        const val OWN_CONNECTION_TIME_MS = 30_000L

        /** The board may report this phone as connected for some seconds after it disconnected. */
        const val OWN_DISCONNECTION_TIME_MS = 10_000L
    }
}

/** Not connected, or over Wi-Fi although BLE is preferred: seeing the board makes a difference. */
internal fun isWaitingForBle(
    status: WebsocketStatus,
    link: ConnectionLink,
    preference: ConnectionPreference,
): Boolean = status != WebsocketStatus.CONNECTED ||
    (preference == ConnectionPreference.PreferBluetooth && link.transport == DeviceTransport.WIFI)

/** The app is in use and a device paired over BLE [isWaitingForBle]: worth scanning for it. */
internal val DeviceConnectionManager.isMissingBleDevice: Flow<Boolean>
    get() = combine(isPaused, allDevicesWithState) { paused, devices ->
        !paused && devices.any {
            !it.device.bleId.isNullOrEmpty() && isWaitingForBle(it.websocketStatus, it.link, it.connectionPreference)
        }
    }
