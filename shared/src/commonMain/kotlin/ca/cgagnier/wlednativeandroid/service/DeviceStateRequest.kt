package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

private val logger = Logger.withTag("DeviceStateRequest")

/**
 * A device's state from a [DeviceStateRequest].
 *
 * @property bleRssi The BLE signal when the device was reached over BLE; null over Wi-Fi.
 * @property isApplied False when the device is in range but couldn't be changed.
 */
class ReachedState(val state: State, val bleRssi: Int? = null, val isApplied: Boolean = true)

/**
 * Reads or changes a device's state once, e.g. for a widget while the app isn't open: over Wi-Fi, and also over BLE
 * when that takes longer than [WIFI_HEAD_START]. The first result counts. With another [connectionPreference], BLE
 * comes first, and Wi-Fi is only used when BLE fails, or never.
 *
 * @param sendOverWifi Posts to the device at an address; null without a usable answer.
 * @param readBroadcast Listens for the broadcast of the board with a BLE id.
 * @param sendOverBle Changes a device's state over BLE and returns the new one; null when it couldn't be reached.
 */
class DeviceStateRequest(
    private val sendOverWifi: suspend (address: String, patch: JsonPost) -> State?,
    private val readBroadcast: suspend (bleId: String) -> BleBroadcast? = { null },
    private val sendOverBle: suspend (device: Device, patch: JsonPost) -> State? = { _, _ -> null },
    private val connectionPreference: suspend () -> ConnectionPreference = { ConnectionPreference.PreferWifi },
) {
    /**
     * @param device Null when the app doesn't know the device (any more): then only Wi-Fi is used.
     * @return null when the device can't be reached.
     */
    suspend fun send(device: Device?, address: String, patch: JsonPost): ReachedState? = coroutineScope {
        val preference = device?.let { connectionPreference().forDevice(it) } ?: ConnectionPreference.PreferWifi
        if (device != null && preference != ConnectionPreference.PreferWifi) {
            val overBle = overBle(device, device.bleId.orEmpty(), patch)
            if (overBle?.isApplied == true || preference == ConnectionPreference.BluetoothOnly) {
                return@coroutineScope overBle
            }
            return@coroutineScope overWifi(address, patch) ?: overBle
        }
        val wifi = async { overWifi(address, patch) }
        withTimeoutOrNull(WIFI_HEAD_START) { wifi.await() }?.let { return@coroutineScope it }
        val bleId = device?.bleId
        if (bleId.isNullOrEmpty()) return@coroutineScope wifi.await()

        val ble = async { overBle(device, bleId, patch) }
        firstApplied(wifi, ble).also {
            wifi.cancel()
            ble.cancel()
        }
    }

    private suspend fun overWifi(address: String, patch: JsonPost): ReachedState? =
        if (address.isEmpty()) null else sendOverWifi(address, patch)?.let { ReachedState(it) }

    private suspend fun firstApplied(a: Deferred<ReachedState?>, b: Deferred<ReachedState?>): ReachedState? {
        val (first, other) = select {
            a.onAwait { it to b }
            b.onAwait { it to a }
        }
        return if (first?.isApplied == true) first else other.await() ?: first
    }

    /** A board also broadcasts its state: that is enough to read it, and shows the real state after a failed change. */
    private suspend fun overBle(device: Device, bleId: String, patch: JsonPost): ReachedState? = coroutineScope {
        val isChange = patch.isOn != null || patch.brightness != null
        val broadcast = async { readBroadcast(bleId) }
        val state = if (isChange) sendOverBle(device, patch) else null
        val heard = if (state == null || broadcast.isCompleted) broadcast.await() else null
        broadcast.cancel()
        when {
            state != null -> ReachedState(state, heard?.rssi ?: BleBroadcast.UNKNOWN_RSSI)
            heard != null -> ReachedState(heard.state, heard.rssi, isApplied = !isChange)
            else -> null
        }
    }

    companion object {
        /** Over Wi-Fi, a device usually answers within this time; then nothing has to connect over BLE. */
        val WIFI_HEAD_START = 1.seconds

        private const val WIFI_TIMEOUT_SECONDS = 5L

        /** For [sendOverWifi]. */
        fun overWifi(apiFactory: DeviceApiFactory): suspend (String, JsonPost) -> State? = { address, patch ->
            try {
                val response = apiFactory.create(address, WIFI_TIMEOUT_SECONDS).postJson(patch)
                response.body?.takeIf { response.isSuccessful }
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                logger.w(e) { "No answer from $address" }
                null
            }
        }
    }
}
