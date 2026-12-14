package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import io.ktor.client.HttpClient
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.flow.Flow
import platform.Foundation.NSData
import platform.Foundation.create

actual val BLE_PAGE_SCHEME: String = "wled-ble"

/**
 * A device's page over BLE for the Swift code: [BlePageLoader] and [BlePageBridge] without default arguments and
 * callbacks.
 */
class BleDevicePage internal constructor(
    device: Device,
    client: HttpClient,
    connectionManager: DeviceConnectionManager,
    firmwareUpdate: BleFirmwareUpdate,
) {
    private val updates = connectionManager.bleUpdates(device.macAddress)
    private val loader = BlePageLoader(client, device.macAddress, updates) { onProgress, send ->
        firmwareUpdate.run(device, onProgress, send)
    }
    private val bridge = BlePageBridge()

    /** Answers the web view's own requests, see [BlePageLoader.load]. */
    suspend fun load(method: String, path: String): BlePageResponse = loader.load(method, path)

    /** @see BlePageBridge.messages */
    fun messages(message: String): Flow<String> = bridge.messages(message, loader)
}

/** [BlePageResponse.body] for Swift. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
val BlePageResponse.data: NSData
    get() = if (body.isEmpty()) {
        NSData()
    } else {
        body.usePinned { NSData.create(bytes = it.addressOf(0), length = body.size.toULong()) }
    }
