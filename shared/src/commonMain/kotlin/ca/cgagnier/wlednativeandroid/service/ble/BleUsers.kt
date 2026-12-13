package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * Counts what needs a device's BLE connection: an open device page, a request, a changed state. A board accepts one
 * phone only, so the app isn't connected without need: the device list shows what the board broadcasts
 * ([BleBroadcast]).
 *
 * @param onChange Whether a device's BLE connection is needed, when that changes.
 */
internal class BleUsers(
    private val scope: CoroutineScope,
    private val onChange: (mac: String, isUsed: Boolean) -> Unit,
) {
    private val lock = SynchronizedObject()
    private val counts = mutableMapOf<String, Int>()

    fun isUsed(mac: String): Boolean = synchronized(lock) { mac in counts }

    /** Runs [block] with the device's BLE connection needed, and until [LINGER] after it. */
    suspend fun <T> use(mac: String, block: suspend () -> T): T {
        count(mac, 1)
        return try {
            block()
        } finally {
            scope.launch {
                delay(LINGER)
                count(mac, -1)
            }
        }
    }

    private fun count(mac: String, change: Int) = synchronized(lock) {
        val before = counts[mac] ?: 0
        val after = before + change
        if (after > 0) counts[mac] = after else counts.remove(mac)
        if (before == 0 || after == 0) onChange(mac, after > 0)
    }

    private companion object {
        /** The next change or page often follows soon, and connecting takes a few seconds. */
        val LINGER = 5.seconds
    }
}

/** Keeps the device reachable over BLE until cancelled, e.g. while its page is open. Wi-Fi is still preferred. */
suspend fun DeviceConnectionManager.keepBleConnected(macAddress: String): Nothing =
    bleUsers.use(macAddress) { awaitCancellation() }
