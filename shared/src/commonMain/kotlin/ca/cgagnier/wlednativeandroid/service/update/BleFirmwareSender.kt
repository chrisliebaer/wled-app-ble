package ca.cgagnier.wlednativeandroid.service.update

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.api.ApiResponse
import ca.cgagnier.wlednativeandroid.service.ble.BleFirmwareUpdate
import ca.cgagnier.wlednativeandroid.service.ble.BlePageLoader
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import io.ktor.client.HttpClient

/**
 * Sends a firmware file over BLE, the same way as the board's own update page.
 *
 * @param client Sends requests over BLE.
 * @param isBleEnabled Whether the user has Bluetooth enabled in the app.
 */
class BleFirmwareSender(
    private val client: HttpClient,
    private val update: BleFirmwareUpdate,
    private val isBleEnabled: suspend () -> Boolean,
) {
    /** Whether the app may reach [device] over BLE. */
    suspend fun isUsableFor(device: Device): Boolean = !device.bleId.isNullOrEmpty() && isBleEnabled()

    /** @param onProgress Gets the percentage sent. */
    suspend fun send(
        device: Device,
        firmware: ByteArray,
        skipValidation: Boolean,
        onProgress: (Int) -> Unit,
    ): ApiResponse<String> {
        val loader = BlePageLoader(client, device.macAddress) { onSent, send -> update.run(device, onSent, send) }
        val path = "/update?skipValidation=" + if (skipValidation) 1 else 0
        val response = loader.load("POST", path, firmware, onProgress)
        val text = response.body.decodeToString()
        return if (response.status == BleProtocol.STATUS_OK) {
            ApiResponse(code = response.status, body = text)
        } else {
            ApiResponse(code = response.status, errorBody = text.ifEmpty { CONNECTION_LOST })
        }
    }

    private companion object {
        const val CONNECTION_LOST = "The Bluetooth connection to the board was lost, the update has failed."
    }
}
