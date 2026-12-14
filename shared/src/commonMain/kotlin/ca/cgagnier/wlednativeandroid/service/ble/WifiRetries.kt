package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import ca.cgagnier.wlednativeandroid.shared.SynchronizedObject
import ca.cgagnier.wlednativeandroid.shared.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * Saves a device's Wi-Fi connection pointless attempts: the board tells over BLE whether it is connected to a
 * network. While it isn't, Wi-Fi isn't tried, and as soon as it is, Wi-Fi is tried at once. That doesn't mean that this
 * phone can reach it there, so attempts go on as usual after that, but less often while BLE is connected.
 */
internal class WifiRetries(private val wifi: DeviceConnection, private val scope: CoroutineScope) {
    private val lock = SynchronizedObject()
    private var isStarted = false

    /** What the board said last; null: unknown. */
    private var boardHasWifi: Boolean? = null
    private var expiry: Job? = null

    /** The connection is used from now on, or not any more. What the board said before doesn't count. */
    fun setStarted(isStarted: Boolean) = synchronized(lock) {
        this.isStarted = isStarted
        forget()
    }

    /** The board's broadcast; it counts until the next one, or until the board isn't heard for [BROADCAST_LIFETIME]. */
    fun onBroadcast(hasWifi: Boolean) {
        onBoardWifi(hasWifi)
        synchronized(lock) {
            expiry?.cancel()
            expiry = scope.launch {
                delay(BROADCAST_LIFETIME)
                onBoardLost()
            }
        }
    }

    /** @param ipAddress From the board's info, sent over the BLE connection. Empty: not connected to a network. */
    fun onInfo(ipAddress: String?) {
        if (ipAddress != null) onBoardWifi(ipAddress.isNotEmpty())
    }

    fun onBleConnected() {
        synchronized(lock) { expiry?.cancel() }
        wifi.setReachedOtherwise(true)
    }

    fun onBleDisconnected() {
        wifi.setReachedOtherwise(false)
        synchronized(lock) {
            if (!isStarted || wifi.status.value == WebsocketStatus.CONNECTED) return
            forget()
        }
        wifi.resume() // the next attempt may be minutes away
    }

    private fun onBoardWifi(hasWifi: Boolean) {
        val isNew = synchronized(lock) {
            if (!isStarted || wifi.status.value == WebsocketStatus.CONNECTED) return
            (boardHasWifi != hasWifi).also { boardHasWifi = hasWifi }
        }
        if (isNew) if (hasWifi) wifi.resume() else wifi.pause()
    }

    /** The board may be back on Wi-Fi without this phone hearing it. */
    private fun onBoardLost() {
        val wasHeldBack = synchronized(lock) { (isStarted && boardHasWifi == false).also { boardHasWifi = null } }
        if (wasHeldBack) wifi.resume()
    }

    private fun forget() {
        boardHasWifi = null
        expiry?.cancel()
    }

    private companion object {
        val BROADCAST_LIFETIME = 20.seconds
    }
}
