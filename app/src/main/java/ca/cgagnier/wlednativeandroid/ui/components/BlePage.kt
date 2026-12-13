package ca.cgagnier.wlednativeandroid.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Host name ending of device pages loaded over BLE: `http://<mac>.wled-ble.invalid/`; only the app's web view answers
 * it ([CustomWebViewClient]). An `http` address, because the page's `fetch()` calls refuse other schemes before the
 * app is asked; `.invalid` never resolves (RFC 6761), so a request the app doesn't answer fails instead of leaving
 * the phone.
 */
const val BLE_PAGE_HOST_SUFFIX = ".wled-ble.invalid"

/** How long one file of the page may take over BLE: the 40 KB page needs ~2,000 notifications at the smallest MTU. */
val BLE_PAGE_TIMEOUT: Duration = 60.seconds

/** Where the BLE bridge is available: pages loaded over BLE only ([blePageUrl]), never a Wi-Fi page. */
const val BLE_BRIDGE_ORIGIN_RULE = "http://*$BLE_PAGE_HOST_SUFFIX"

/** Name of the message channel the web view adds to BLE pages (`window.wledBle`), see [BLE_BRIDGE_SCRIPT]. */
const val BLE_BRIDGE_NAME = "wledBle"

/**
 * Runs before the page's own scripts on BLE pages: each `fetch()` POST with a text body (the page's state changes,
 * `POST /json/si`) goes to the app over [BLE_BRIDGE_NAME] as `{"id","path","body"}`, because Android's web view gives
 * the app a request's headers but not its body. The app's reply (`{"id","status","type","body"}`, [BlePageBridge])
 * becomes the `fetch()` response. Other requests are left as they are.
 */
const val BLE_BRIDGE_SCRIPT = """(() => {
  const bridge = window.$BLE_BRIDGE_NAME;
  if (!bridge) return;
  const fetchOriginal = window.fetch;
  const waiting = new Map();
  let lastId = 0;
  bridge.onmessage = (event) => {
    const reply = JSON.parse(event.data);
    const resolve = waiting.get(reply.id);
    if (!resolve) return;
    waiting.delete(reply.id);
    resolve(new Response(reply.body, {status: reply.status, headers: {"Content-Type": reply.type}}));
  };
  window.fetch = (url, options) => {
    if (!options || typeof options.body !== "string" || String(options.method).toUpperCase() !== "POST") {
      return fetchOriginal(url, options);
    }
    const target = new URL(url, location.href);
    const id = ++lastId;
    return new Promise((resolve) => {
      waiting.set(id, resolve);
      bridge.postMessage(JSON.stringify({id: id, path: target.pathname + target.search, body: options.body}));
    });
  };
})();"""

/**
 * Answers the messages of [BLE_BRIDGE_SCRIPT]: a POST from the page goes to [BlePageLoader.load], and the reply
 * carries the same `id` so the script can match it to its `fetch()`.
 */
class BlePageBridge {
    /**
     * @property text The reply message for the script.
     * @property path The requested path, for the log; null in an unreadable message.
     */
    class Reply(val text: String, val path: String?, val status: Int, val size: Int)

    /** @param loader The current device's loader; null when there is none (the reply is then 503). */
    suspend fun answer(message: String, loader: BlePageLoader?): Reply {
        val request = runCatching { Json.parseToJsonElement(message) as? JsonObject }.getOrNull()
        val id = request?.get("id")?.jsonPrimitive?.intOrNull
        val path = request?.get("path")?.jsonPrimitive?.contentOrNull
        val body = request?.get("body")?.jsonPrimitive?.contentOrNull
        val response = when {
            id == null || path == null || body == null -> BlePageResponse(BleProtocol.STATUS_BAD_REQUEST, TEXT_TYPE)
            loader == null -> BlePageResponse(BleProtocol.STATUS_BUSY, TEXT_TYPE)
            else -> loader.load("POST", path, body)
        }
        val text = buildJsonObject {
            put("id", id)
            put("status", response.status)
            put("type", response.mimeType)
            put("body", response.body.decodeToString())
        }.toString()
        return Reply(text, path, response.status, response.body.size)
    }
}

/** The page address of a device reached over BLE. */
fun blePageUrl(macAddress: String): String = "http://${macAddress.lowercase()}$BLE_PAGE_HOST_SUFFIX/"

/** Whether a request's host belongs to a page loaded over BLE ([blePageUrl]). */
fun isBlePageHost(host: String?): Boolean = host?.endsWith(BLE_PAGE_HOST_SUFFIX, ignoreCase = true) == true

/**
 * The address to load for [device]: [blePageUrl] while it is reached over BLE, otherwise its Wi-Fi address.
 * Changes when the device's connection switches between Wi-Fi and BLE.
 */
@Composable
fun rememberDevicePageUrl(device: Device, connectionManager: DeviceConnectionManager): String {
    val mac = device.macAddress
    val transportFlow = remember(connectionManager, mac) {
        connectionManager.allDevicesWithState
            .map { devices -> devices.transportOf(mac) }
            .distinctUntilChanged()
    }
    val transport by transportFlow.collectAsState(
        initial = connectionManager.allDevicesWithState.value.transportOf(mac),
    )
    return if (transport == DeviceTransport.BLE) blePageUrl(mac) else device.getDeviceUrl()
}

private fun List<DeviceWithState>.transportOf(mac: String) =
    firstOrNull { it.device.macAddress == mac }?.link?.transport

/** What the web view gets for one request of a page loaded over BLE. */
class BlePageResponse(val status: Int, val mimeType: String, val body: ByteArray = ByteArray(0)) {
    val reasonPhrase: String
        get() = REASON_PHRASES[status] ?: "Error"

    /** For text: the board sends UTF-8. */
    val charset: String?
        get() = if (mimeType.startsWith("text/") || mimeType == JSON_TYPE) "utf-8" else null

    private companion object {
        val REASON_PHRASES = mapOf(
            BleProtocol.STATUS_OK to "OK",
            BleProtocol.STATUS_BAD_REQUEST to "Bad Request",
            BleProtocol.STATUS_NOT_FOUND to "Not Found",
            BleProtocol.STATUS_METHOD_NOT_ALLOWED to "Method Not Allowed",
            STATUS_PAYLOAD_TOO_LARGE to "Payload Too Large",
            STATUS_BAD_GATEWAY to "Bad Gateway",
            BleProtocol.STATUS_BUSY to "Service Unavailable",
        )
    }
}

/**
 * Answers the device page's requests over BLE: sends `GET <path>` with [request] and turns the board's answer into
 * a [BlePageResponse]. Gzipped content is unzipped here (the web view doesn't unzip what the app supplies), and
 * `ws` is set to -1 in the info, so the page doesn't try a WebSocket: over BLE there is none. The page's state
 * changes (`POST /json/si`) arrive with their body through [BlePageBridge] and go to [apply]; the settings PIN
 * (`POST /json/cfg`) goes to [request], with the body on the line after the request line.
 *
 * @param apply Applies a state patch over BLE; the board's state and info afterwards, or null without an answer.
 * @param request Sends a request line over BLE; null when there is no answer (BLE dropped, timeout).
 */
class BlePageLoader(
    private val apply: suspend (patch: String) -> BleMessage? = { null },
    private val request: suspend (line: String) -> BleMessage?,
) {

    /** @param body A POST's body ([BlePageBridge]); the web view's own requests have none. */
    suspend fun load(method: String, path: String, body: String? = null): BlePageResponse = when {
        method.equals("GET", ignoreCase = true) -> answer(request("GET $path"), path)
        method.equals("POST", ignoreCase = true) -> post(path, body)
        else -> error(BleProtocol.STATUS_METHOD_NOT_ALLOWED)
    }

    /** Over HTTP, other paths take POSTs too; over BLE, the board only takes state changes and the settings PIN. */
    private suspend fun post(path: String, body: String?): BlePageResponse {
        val isState = path == STATE_INFO_PATH
        val write = if (isState) body.orEmpty() else "POST $path\n$body"
        return when {
            !isState && path != CONFIG_PATH -> error(BleProtocol.STATUS_METHOD_NOT_ALLOWED)
            body == null -> error(BleProtocol.STATUS_BAD_REQUEST)
            write.encodeToByteArray().size > BleProtocol.MAX_WRITE_LENGTH -> error(STATUS_PAYLOAD_TOO_LARGE)
            isState -> answer(apply(write), path)
            else -> answer(request(write), path)
        }
    }

    /** The board's answer to [path] as the web view gets it. */
    private fun answer(message: BleMessage?, path: String): BlePageResponse {
        if (message == null) return error(BleProtocol.STATUS_BUSY)
        // The web view accepts no 1xx/3xx status here (304 only answers a request with an ETag, which isn't sent)
        if (message.status !in ACCEPTED_STATUS) return error(STATUS_BAD_GATEWAY)
        var body = message.body
        if (message.headers["content-encoding"] == "gzip") body = gunzip(body) ?: return error(STATUS_BAD_GATEWAY)
        if (message.isOk && path in INFO_PATHS) body = withoutWebSocket(body, path)
        val type = message.headers["content-type"]?.substringBefore(';')?.trim()
            ?: if (path.startsWith("/json")) JSON_TYPE else BINARY_TYPE
        return BlePageResponse(message.status, type, body)
    }

    private fun error(status: Int) = BlePageResponse(status, TEXT_TYPE)

    private fun gunzip(bytes: ByteArray): ByteArray? = try {
        GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
    } catch (_: IOException) {
        null
    }

    private fun withoutWebSocket(body: ByteArray, path: String): ByteArray {
        val root = runCatching { Json.parseToJsonElement(body.decodeToString()) }.getOrNull() as? JsonObject
            ?: return body
        val patched = if (path == INFO_PATH) {
            root.withoutWebSocket()
        } else {
            val info = root["info"] as? JsonObject ?: return body
            JsonObject(root + ("info" to info.withoutWebSocket()))
        }
        return patched.toString().encodeToByteArray()
    }

    private fun JsonObject.withoutWebSocket() = JsonObject(this + ("ws" to JsonPrimitive(NO_WEBSOCKET)))

    private companion object {
        const val INFO_PATH = "/json/info"
        const val STATE_INFO_PATH = "/json/si"
        const val CONFIG_PATH = "/json/cfg"
        val INFO_PATHS = setOf(INFO_PATH, STATE_INFO_PATH)
        val ACCEPTED_STATUS = (200..299) + (400..599)

        /** What the board reports when it's built without WebSockets; the page then doesn't open one. */
        const val NO_WEBSOCKET = -1
    }
}

private const val JSON_TYPE = "application/json"
private const val TEXT_TYPE = "text/plain"
private const val BINARY_TYPE = "application/octet-stream"
private const val STATUS_BAD_GATEWAY = 502
private const val STATUS_PAYLOAD_TOO_LARGE = 413
