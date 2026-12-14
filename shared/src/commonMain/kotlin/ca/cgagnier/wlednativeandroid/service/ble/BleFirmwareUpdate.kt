package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** @property percent How much of the firmware is sent. */
data class BleUpdateProgress(val device: Device, val percent: Int)

/** The app's part of a firmware update: keeps it running in the background, and tells the user the result. */
interface BleUpdateObserver {
    fun onStarted()

    /** @param answer The board's answer; empty when the connection was lost. */
    fun onFinished(device: Device, isOk: Boolean, answer: String)
}

/**
 * Sends a firmware update over BLE that goes on when the user leaves the device's page or the app.
 *
 * @param scope The app's scope: the page's own ends with the page.
 */
class BleFirmwareUpdate(private val scope: CoroutineScope, private val observer: BleUpdateObserver) {
    private val _progress = MutableStateFlow<BleUpdateProgress?>(null)

    /** The running update, or null. */
    val progress: StateFlow<BleUpdateProgress?> = _progress.asStateFlow()

    /**
     * @param onProgress Gets the percentage sent, for the page.
     * @param send Sends the firmware and returns the board's answer.
     */
    suspend fun run(
        device: Device,
        onProgress: (Int) -> Unit,
        send: suspend (onProgress: (Int) -> Unit) -> BlePageResponse,
    ): BlePageResponse {
        if (!_progress.compareAndSet(null, BleUpdateProgress(device, 0))) {
            return BlePageResponse(
                BleProtocol.STATUS_BUSY,
                "text/plain",
                "Another update is running".encodeToByteArray(),
            )
        }
        return scope.async {
            try {
                observer.onStarted()
                val response = send { percent ->
                    _progress.value = BleUpdateProgress(device, percent)
                    onProgress(percent)
                }
                observer.onFinished(
                    device,
                    response.status == BleProtocol.STATUS_OK,
                    response.body.decodeToString(),
                )
                response
            } finally {
                _progress.value = null
            }
        }.await()
    }
}
