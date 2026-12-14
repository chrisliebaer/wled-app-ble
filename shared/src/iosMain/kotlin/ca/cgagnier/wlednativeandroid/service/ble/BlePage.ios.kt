package ca.cgagnier.wlednativeandroid.service.ble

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
class BleDevicePage internal constructor(client: HttpClient, mac: String, updates: Flow<BleMessage>) {
    private val loader = BlePageLoader(client, mac, updates)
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
