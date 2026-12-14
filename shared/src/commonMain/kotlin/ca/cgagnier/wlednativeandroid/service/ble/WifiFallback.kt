package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * Holds a device's Wi-Fi connection back while BLE can reach the device ([ConnectionPreference.PreferBluetooth]).
 * Nothing happens before [start] and after [stop].
 *
 * @param wait How long BLE may take to reach the device before Wi-Fi is used.
 */
internal class WifiFallback(
    private val wifi: DeviceConnection,
    private val scope: CoroutineScope,
    private val wait: Duration,
) {
    private val lock = SynchronizedObject()
    private var isStarted = false
    private var isInUse = false
    private var waiting: Job? = null

    /** Also expedites the next attempt when Wi-Fi is in use but doesn't reach the device. */
    fun start() {
        val isInUse = synchronized(lock) {
            isStarted = true
            if (!isInUse && waiting?.isActive != true) waitForBle()
            isInUse
        }
        if (isInUse) wifi.connect()
    }

    fun stop() {
        synchronized(lock) { isStarted = false }
        holdBack()
    }

    /** BLE reaches the device: disconnects Wi-Fi. */
    fun holdBack() {
        val wasInUse = synchronized(lock) {
            waiting?.cancel()
            isInUse.also { isInUse = false }
        }
        if (wasInUse) wifi.pause()
    }

    /** BLE has [wait] from now on to reach the device. Wi-Fi stays when it is already in use. */
    fun useLater() = synchronized(lock) { if (isStarted && !isInUse) waitForBle() }

    /** BLE can't reach the device. */
    fun useNow() {
        val isNew = synchronized(lock) {
            waiting?.cancel()
            (isStarted && !isInUse).also { if (it) isInUse = true }
        }
        if (isNew) wifi.resume()
    }

    private fun waitForBle() {
        waiting?.cancel()
        waiting = scope.launch {
            delay(wait)
            useNow()
        }
    }
}
