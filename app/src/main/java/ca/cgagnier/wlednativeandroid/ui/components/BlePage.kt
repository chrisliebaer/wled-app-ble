package ca.cgagnier.wlednativeandroid.ui.components

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.ble.BleHttpEngine
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.bleupdate.BleFirmwareUpdate
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cache.InvalidCacheStateException
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlin.io.encoding.Base64

/**
 * Host name ending of device pages loaded over BLE: `http://<mac>.wled-ble.invalid/`; only the app's web view answers
 * it ([CustomWebViewClient]). An `http` address, because the page's `fetch()` calls refuse other schemes before the
 * app is asked; `.invalid` never resolves (RFC 6761), so a request the app doesn't answer fails instead of leaving
 * the phone.
 */
const val BLE_PAGE_HOST_SUFFIX = ".wled-ble.invalid"

/** Where the BLE bridge is available: pages loaded over BLE only ([blePageUrl]), never a Wi-Fi page. */
const val BLE_BRIDGE_ORIGIN_RULE = "http://*$BLE_PAGE_HOST_SUFFIX"

/** Name of the message channel the web view adds to BLE pages (`window.wledBle`), see [BLE_BRIDGE_SCRIPT]. */
const val BLE_BRIDGE_NAME = "wledBle"

/** What [BLE_BRIDGE_SCRIPT] sends to get the board's updates ([BlePageBridge.updates]). */
const val BLE_UPDATES_REQUEST = """{"updates":true}"""

/**
 * Runs before the page's own scripts on BLE pages and connects them to the app over [BLE_BRIDGE_NAME]:
 * - Each `fetch()` POST with a text body goes to the app as `{"id","path","body"}`, because Android's web view gives
 *   the app a request's headers but not its body. The app's reply (`{"id","status","type","body"}`, [BlePageBridge])
 *   becomes the `fetch()` response. Other requests are left as they are.
 * - An upload (a form with a file, sent to `/upload` with `fetch()` or `XMLHttpRequest`) goes to the app as
 *   `{"id","path","data"}`, with the file's name in the path and its content in Base64.
 * - The firmware update form goes to the app in the same way, after a question to the user. `{"progress"}` messages
 *   from the app say how many percent are sent; they and the board's answer are shown on the page.
 * - The page's WebSocket to the board (`/ws`) becomes a `BleSocket`, because the web view can't pass a WebSocket to
 *   the app. The board's updates (`{"update"}`) arrive as its messages, and what the page sends is a POST to
 *   `/json/si`. For "Peek" (`{"lv":true}`), it asks the board for pictures (`/live`), at most 10 per second.
 */
const val BLE_BRIDGE_SCRIPT = """(() => {
  const bridge = window.$BLE_BRIDGE_NAME;
  if (!bridge) return;
  const PEEK_INTERVAL = 100, PEEK_RETRY = 1000; // ms
  const fetchOriginal = window.fetch;
  const WebSocketOriginal = window.WebSocket;
  const waiting = new Map();
  let lastId = 0;
  let socket = null;
  let onProgress = null;
  bridge.onmessage = (event) => {
    const reply = JSON.parse(event.data);
    if (reply.update !== undefined) {
      if (socket) socket.emit("message", reply.update);
      return;
    }
    if (reply.progress !== undefined) {
      if (onProgress) onProgress(reply.progress);
      return;
    }
    const resolve = waiting.get(reply.id);
    if (!resolve) return;
    waiting.delete(reply.id);
    resolve(new Response(reply.body, {status: reply.status, headers: {"Content-Type": reply.type}}));
  };
  const post = (path, content) => new Promise((resolve) => {
    const id = ++lastId;
    waiting.set(id, resolve);
    bridge.postMessage(JSON.stringify({id: id, path: path, ...content}));
  });
  const base64 = (file) => new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result.substring(reader.result.indexOf(",") + 1)); // After "data:...;base64,"
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  });
  const upload = async (form) => {
    const file = [...form.values()].find((value) => value instanceof File);
    if (!file) return new Response("No file", {status: 400});
    return post("/upload?name=" + encodeURIComponent(file.name), {data: await base64(file)});
  };
  const isUpdate = (form) => new URL(form.action, location.href).pathname === "/update";
  const confirmUpdate = () => confirm("Update over Bluetooth?\n\nWiFi connections to this board will be lost until " +
    "the update is finished.\n\nOnly firmware with Bluetooth support can be reached over Bluetooth afterwards.");
  const update = async (form) => {
    const status = document.getElementById("Noupd"); // "Updating...", shown by the page
    const fields = new FormData(form);
    onProgress = (percent) => {
      status.textContent = "Updating... " + percent + "%. Please keep the phone near the board.";
    };
    onProgress(0);
    const path = "/update?skipValidation=" + fields.get("skipValidation");
    const response = await post(path, {data: await base64(fields.get("update"))});
    status.textContent = await response.text() || "The connection to the board was lost, the update has failed.";
    document.getElementById("backbtn").classList.remove("hide");
  };
  document.addEventListener("submit", (event) => {
    if (!isUpdate(event.target)) return;
    event.preventDefault();
    if (confirmUpdate()) update(event.target);
    else event.stopPropagation(); // Before the page hides its form
  }, true);
  const submitOriginal = HTMLFormElement.prototype.submit;
  HTMLFormElement.prototype.submit = function() { // "Auto update"
    if (!isUpdate(this)) submitOriginal.call(this);
    else if (confirmUpdate()) update(this);
    else location.reload(); // The page has hidden its form already
  };
  const isUpload = (url, method, body) => body instanceof FormData && String(method).toUpperCase() === "POST" &&
    new URL(url, location.href).pathname === "/upload";
  window.fetch = (url, options) => {
    if (options && isUpload(url, options.method, options.body)) return upload(options.body);
    if (!options || typeof options.body !== "string" || String(options.method).toUpperCase() !== "POST") {
      return fetchOriginal(url, options);
    }
    const target = new URL(url, location.href);
    return post(target.pathname + target.search, {body: options.body});
  };
  const xhr = XMLHttpRequest.prototype;
  const openOriginal = xhr.open, sendOriginal = xhr.send;
  xhr.open = function(method, url, ...rest) {
    this.bleRequest = {method: method, url: url};
    return openOriginal.call(this, method, url, ...rest);
  };
  xhr.send = function(body) {
    if (!this.bleRequest || !isUpload(this.bleRequest.url, this.bleRequest.method, body)) {
      return sendOriginal.call(this, body);
    }
    upload(body).then(async (response) => {
      const text = await response.text();
      const result = {readyState: 4, status: response.status, responseText: text, response: text};
      for (const name in result) Object.defineProperty(this, name, {value: result[name]});
      for (const type of ["readystatechange", "load", "loadend"]) this.dispatchEvent(new ProgressEvent(type));
    }, () => this.dispatchEvent(new ProgressEvent("error")));
  };
  class BleSocket extends EventTarget {
    readyState = WebSocketOriginal.CONNECTING;
    peek = false;
    peekRunning = false;
    constructor() {
      super();
      socket = this;
      setTimeout(() => {
        if (this.readyState !== WebSocketOriginal.CONNECTING) return;
        this.readyState = WebSocketOriginal.OPEN;
        bridge.postMessage('$BLE_UPDATES_REQUEST');
        this.emit("open");
      });
    }
    emit(type, data) {
      const event = new MessageEvent(type, {data: data});
      if (this["on" + type]) this["on" + type](event);
      this.dispatchEvent(event);
    }
    async send(text) {
      const peek = JSON.parse(text).lv;
      if (peek !== undefined) {
        this.peek = peek;
        if (peek) this.runPeek();
        return;
      }
      const response = await window.fetch("/json/si", {method: "POST", body: text});
      if (response.ok) this.emit("message", await response.text());
    }
    close() {
      if (this.readyState === WebSocketOriginal.CLOSED) return;
      this.readyState = WebSocketOriginal.CLOSED;
      if (socket === this) socket = null;
      this.emit("close");
    }
    async runPeek() {
      if (this.peekRunning) return;
      this.peekRunning = true;
      while (this.peek && this.readyState === WebSocketOriginal.OPEN) {
        const started = performance.now();
        const response = document.hidden ? null : await fetchOriginal("/live").catch(() => null);
        const picture = response && response.ok ? await response.arrayBuffer() : null;
        if (picture && this.peek) this.emit("message", picture);
        const interval = picture ? PEEK_INTERVAL : PEEK_RETRY;
        await new Promise((next) => setTimeout(next, interval - (performance.now() - started)));
      }
      this.peekRunning = false;
    }
  }
  window.WebSocket = class extends WebSocketOriginal {
    constructor(url, protocols) {
      if (new URL(url).hostname === location.hostname) return new BleSocket();
      super(url, protocols);
    }
  };
})();"""

/**
 * The app's side of [BLE_BRIDGE_SCRIPT]: passes the page's POSTs to [BlePageLoader.load], and the board's updates to
 * the page. A reply carries the same `id` as its message, so the script can match it to its `fetch()`.
 */
class BlePageBridge {
    /**
     * @property text The reply message for the script.
     * @property path The requested path, for the log; null in an unreadable message.
     */
    class Reply(val text: String, val path: String?, val status: Int, val size: Int)

    /**
     * @param loader The current device's loader; null when there is none (the reply is then 503).
     * @param onProgress Gets messages for the script during a firmware update.
     */
    suspend fun answer(message: String, loader: BlePageLoader?, onProgress: (String) -> Unit = {}): Reply {
        val request = runCatching { Json.parseToJsonElement(message) as? JsonObject }.getOrNull()
        val id = request?.get("id")?.jsonPrimitive?.intOrNull
        val path = request?.get("path")?.jsonPrimitive?.contentOrNull
        val body = request?.get("body")?.jsonPrimitive?.contentOrNull?.encodeToByteArray()
            ?: request?.get("data")?.jsonPrimitive?.contentOrNull?.let { Base64.decode(it) }
        val response = when {
            id == null || path == null || body == null -> BlePageResponse(BleProtocol.STATUS_BAD_REQUEST, TEXT_TYPE)

            loader == null -> BlePageResponse(BleProtocol.STATUS_BUSY, TEXT_TYPE)

            else -> loader.load("POST", path, body) { percent ->
                onProgress(buildJsonObject { put("progress", percent) }.toString())
            }
        }
        val text = buildJsonObject {
            put("id", id)
            put("status", response.status)
            put("type", response.mimeType)
            put("body", response.body.decodeToString())
        }.toString()
        return Reply(text, path, response.status, response.body.size)
    }

    /** The board's updates for the page, after [BLE_UPDATES_REQUEST]: what it would send over its WebSocket. */
    fun updates(loader: BlePageLoader?): Flow<String> = (loader?.updates ?: emptyFlow())
        .filter { it.isOk }
        .map { message -> buildJsonObject { put("update", message.bodyText()) }.toString() }
}

/** The page address of a device reached over BLE. */
fun blePageUrl(macAddress: String): String = "http://${macAddress.lowercase()}$BLE_PAGE_HOST_SUFFIX/"

/** Whether a request's host belongs to a page loaded over BLE ([blePageUrl]). */
fun isBlePageHost(host: String?): Boolean = host?.endsWith(BLE_PAGE_HOST_SUFFIX, ignoreCase = true) == true

/**
 * The address to load for [device]: [blePageUrl] while it is reached over BLE, otherwise its Wi-Fi address.
 * Changes when the device's connection switches between Wi-Fi and BLE.
 *
 * @param displayedUrl The address loaded now, if any: the device's page stays when the connection is lost.
 */
@Composable
fun rememberDevicePageUrl(device: Device, connectionManager: DeviceConnectionManager, displayedUrl: String?): String {
    val devices = connectionManager.allDevicesWithState.collectAsState()
    val pageUrl by remember(device, displayedUrl) {
        derivedStateOf {
            val state = devices.value.firstOrNull { it.device.macAddress == device.macAddress }
            devicePageUrl(device, state, displayedUrl)
        }
    }
    return pageUrl
}

internal fun devicePageUrl(device: Device, state: DeviceWithState?, displayedUrl: String?): String {
    val bleUrl = blePageUrl(device.macAddress)
    val wifiUrl = device.getDeviceUrl()
    val isOverBle = when {
        state == null -> false
        state.isOnline -> state.link.transport == DeviceTransport.BLE
        displayedUrl == bleUrl || displayedUrl == wifiUrl -> displayedUrl == bleUrl
        else -> state.isNearby && !state.isInUseElsewhere // Will be connected over BLE for the page
    }
    return if (isOverBle) bleUrl else wifiUrl
}

/**
 * What the web view gets for one request of a page loaded over BLE.
 *
 * @property disposition The `Content-Disposition` header: the web view downloads the content instead of showing it.
 */
class BlePageResponse(
    val status: Int,
    val mimeType: String,
    val body: ByteArray = ByteArray(0),
    val disposition: String? = null,
) {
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

/** @see BleFirmwareUpdate.run */
typealias UpdateRunner =
    suspend (onProgress: (Int) -> Unit, send: suspend ((Int) -> Unit) -> BlePageResponse) -> BlePageResponse

/**
 * Answers the requests of the device page over BLE, through [client]. Gzipped content is unzipped here (the web view
 * doesn't unzip what the app supplies). The page's POSTs (state changes, settings, uploads) arrive with their body
 * through [BlePageBridge].
 *
 * @param client Sends requests over BLE and keeps files ([ca.cgagnier.wlednativeandroid.service.ble.bleHttpClient]).
 * @param mac The device's MAC address.
 * @property updates The board's state and info after every change, for [BlePageBridge].
 * @param runUpdate Runs a firmware update, so that it goes on without the page ([BleFirmwareUpdate.run]).
 */
class BlePageLoader(
    private val client: HttpClient,
    private val mac: String,
    val updates: Flow<BleMessage> = emptyFlow(),
    private val runUpdate: UpdateRunner = { onProgress, send -> send(onProgress) },
) {

    /**
     * @param body A POST's body ([BlePageBridge]); the web view's own requests have none.
     * @param onProgress Gets the percentage sent of a firmware update.
     */
    suspend fun load(
        method: String,
        path: String,
        body: ByteArray? = null,
        onProgress: (Int) -> Unit = {},
    ): BlePageResponse = when {
        method.equals("GET", ignoreCase = true) -> send(HttpMethod.Get, path)
        !method.equals("POST", ignoreCase = true) -> error(BleProtocol.STATUS_METHOD_NOT_ALLOWED)
        body == null -> error(BleProtocol.STATUS_BAD_REQUEST)
        path.startsWith("/update") -> runUpdate(onProgress) { send(HttpMethod.Post, path, body, it) }
        else -> send(HttpMethod.Post, path, body, onProgress)
    }

    private suspend fun send(
        method: HttpMethod,
        path: String,
        body: ByteArray? = null,
        onProgress: (Int) -> Unit = {},
    ): BlePageResponse = try {
        val response = client.request(blePageUrl(mac).removeSuffix("/") + path) {
            this.method = method
            attributes.put(BleHttpEngine.DEVICE_MAC, mac)
            attributes.put(BleHttpEngine.ON_PROGRESS, onProgress)
            body?.let { setBody(it) }
        }
        answer(path, response.status.value, response.bodyAsBytes(), response.headers)
    } catch (e: InvalidCacheStateException) {
        Log.w(TAG, "304 for $path, but nothing is kept", e)
        error(STATUS_BAD_GATEWAY)
    }

    /** The board's answer to [path] as the web view gets it. */
    private fun answer(path: String, status: Int, content: ByteArray, headers: Headers): BlePageResponse {
        if (status !in ACCEPTED_STATUS) return error(STATUS_BAD_GATEWAY)
        var body = content
        if (headers[HttpHeaders.ContentEncoding] == "gzip") body = gunzip(body) ?: return error(STATUS_BAD_GATEWAY)
        val mimeType = headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
            ?: when {
                path.startsWith("/json") -> JSON_TYPE

                // The web view would take an error of BINARY_TYPE for a failed download (ERR_INVALID_RESPONSE)
                status != BleProtocol.STATUS_OK -> TEXT_TYPE

                else -> BINARY_TYPE
            }
        return BlePageResponse(status, mimeType, body, headers[HttpHeaders.ContentDisposition])
    }

    private fun error(status: Int) = BlePageResponse(status, TEXT_TYPE)

    private fun gunzip(bytes: ByteArray): ByteArray? = try {
        GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
    } catch (_: IOException) {
        null
    }

    private companion object {
        /** The web view accepts no 1xx/3xx status here. */
        val ACCEPTED_STATUS = (200..299) + (400..599)
    }
}

private const val TAG = "BlePage"
private const val JSON_TYPE = "application/json"
private const val TEXT_TYPE = "text/plain"
private const val BINARY_TYPE = "application/octet-stream"
private const val STATUS_BAD_GATEWAY = 502
private const val STATUS_PAYLOAD_TOO_LARGE = 413
