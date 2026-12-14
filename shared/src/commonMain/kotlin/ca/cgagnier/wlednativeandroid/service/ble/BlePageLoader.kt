package ca.cgagnier.wlednativeandroid.service.ble

import co.touchlab.kermit.Logger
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
import okio.Buffer
import okio.IOException
import okio.Source
import okio.buffer
import okio.gzip
import okio.use

private val logger = Logger.withTag("BlePage")
private const val JSON_TYPE = "application/json"
internal const val TEXT_TYPE = "text/plain"
private const val BINARY_TYPE = "application/octet-stream"
private const val STATUS_BAD_GATEWAY = 502
private const val STATUS_PAYLOAD_TOO_LARGE = 413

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

/** Runs a firmware update: calls `send` with what gets the percentage sent, and returns the board's answer. */
typealias UpdateRunner =
    suspend (onProgress: (Int) -> Unit, send: suspend ((Int) -> Unit) -> BlePageResponse) -> BlePageResponse

/**
 * Answers the requests of the device page over BLE, through [client]. Gzipped content is unzipped here (the web view
 * doesn't unzip what the app supplies). The page's POSTs (state changes, settings, uploads) arrive with their body
 * through [BlePageBridge].
 *
 * @param client Sends requests over BLE and keeps files ([bleHttpClient]).
 * @param mac The device's MAC address.
 * @property updates The board's state and info after every change, for [BlePageBridge].
 * @param runUpdate Runs a firmware update, so that it goes on without the page.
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
        logger.w(e) { "304 for $path, but nothing is kept" }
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
        (Buffer().write(bytes) as Source).gzip().buffer().use { it.readByteArray() }
    } catch (_: IOException) {
        null
    }

    private companion object {
        /** The web view accepts no 1xx/3xx status here. */
        val ACCEPTED_STATUS = (200..299) + (400..599)
    }
}
