package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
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
import kotlin.io.encoding.Base64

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

    /**
     * Everything the app sends to the script after [message]: the board's updates (endless) for [BLE_UPDATES_REQUEST],
     * otherwise the reply, and before it the progress of a firmware update.
     */
    fun messages(message: String, loader: BlePageLoader?): Flow<String> = if (message == BLE_UPDATES_REQUEST) {
        updates(loader)
    } else {
        channelFlow { send(answer(message, loader) { trySend(it) }.text) }
    }

    /** The board's updates for the page, after [BLE_UPDATES_REQUEST]: what it would send over its WebSocket. */
    fun updates(loader: BlePageLoader?): Flow<String> = (loader?.updates ?: emptyFlow())
        .filter { it.isOk }
        .map { message -> buildJsonObject { put("update", message.bodyText()) }.toString() }
}
