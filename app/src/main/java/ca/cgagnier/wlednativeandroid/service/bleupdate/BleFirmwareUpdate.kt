package ca.cgagnier.wlednativeandroid.service.bleupdate

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.ui.components.BlePageResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** @property percent How much of the firmware is sent. */
data class BleUpdateProgress(val device: Device, val percent: Int)

/**
 * Sends a firmware update over BLE that goes on when the user leaves the device's page or the app: [BleUpdateService]
 * shows its progress meanwhile, and [BleUpdateNotifications] its result.
 *
 * @param scope The app's scope: the page's own ends with the page.
 * @param startService Starts [BleUpdateService].
 */
class BleFirmwareUpdate(
    private val scope: CoroutineScope,
    private val notifications: BleUpdateNotifications,
    private val startService: () -> Unit,
) {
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
                startService()
                val response = send { percent ->
                    _progress.value = BleUpdateProgress(device, percent)
                    onProgress(percent)
                }
                notifications.showResult(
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
