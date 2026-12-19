package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized
import kotlinx.coroutines.awaitCancellation

/**
 * Counts what needs a device's BLE connection: an open device page, a request, a changed state. A board accepts one
 * phone only, so the app isn't connected without need: the device lists show what the board broadcasts
 * ([BleBroadcast]), and a change from a list connects, sends it and disconnects.
 *
 * @param onChange Whether a device's BLE connection is needed, when that changes.
 */
internal class BleUsers(private val onChange: (mac: String, isUsed: Boolean) -> Unit) {
    private val lock = SynchronizedObject()
    private val counts = mutableMapOf<String, Int>()

    fun isUsed(mac: String): Boolean = synchronized(lock) { mac in counts }

    /** Runs [block] with the device's BLE connection needed. */
    suspend fun <T> use(mac: String, block: suspend () -> T): T {
        count(mac, 1)
        return try {
            block()
        } finally {
            count(mac, -1)
        }
    }

    private fun count(mac: String, change: Int) = synchronized(lock) {
        val before = counts[mac] ?: 0
        val after = before + change
        if (after > 0) counts[mac] = after else counts.remove(mac)
        if (before == 0 || after == 0) onChange(mac, after > 0)
    }
}

/** Keeps the device reachable over BLE until cancelled, e.g. while its page is open. */
suspend fun DeviceConnectionManager.keepBleConnected(macAddress: String): Nothing =
    bleUsers.use(macAddress) { awaitCancellation() }

/** Runs [block] with the device reachable over BLE, e.g. several requests in a row over one connection. */
suspend fun <T> DeviceConnectionManager.withBleConnection(macAddress: String, block: suspend () -> T): T =
    bleUsers.use(macAddress, block)
