package ca.cgagnier.wlednativeandroid.service.ble

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.cache.storage.CacheStorage
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.util.AttributeKey
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import org.koin.core.qualifier.named
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The [bleHttpClient] in Koin; the unnamed `HttpClient` is the Wi-Fi one. */
val BLE_HTTP_CLIENT = named("bleHttpClient")

/** How long one file of the page may take over BLE: the 40 KB page needs ~2,000 notifications at the smallest MTU. */
internal val BLE_HTTP_TIMEOUT: Duration = 60.seconds

/** Sends a request to a board over BLE, see [BleConnection.request]. */
typealias BleRequest = suspend (mac: String, data: ByteArray, onProgress: (Int) -> Unit) -> BleMessage?

/**
 * Sends a Ktor client's requests over BLE ([BleProtocol], Request characteristic) instead of a network: the request's
 * [DEVICE_MAC] says to which board, its URL only counts for the path. Bodies are text or bytes. Without an
 * answer (BLE dropped, timeout), the response is 503.
 *
 * @param request Sends a request to a board over BLE; null when there is no answer.
 */
class BleHttpEngine(private val request: BleRequest) : HttpClientEngineBase("wled-ble") {

    override val config = HttpClientEngineConfig()

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val context = callContext()
        val onProgress = data.attributes.getOrNull(ON_PROGRESS) ?: {}
        val message = request(data.attributes[DEVICE_MAC], requestBytes(data), onProgress)
            ?: BleMessage(BleProtocol.STATUS_BUSY, ByteArray(0))
        return HttpResponseData(
            statusCode = HttpStatusCode.fromValue(message.status),
            requestTime = GMTDate(),
            headers = responseHeaders(message, data.url.encodedPath),
            version = HttpProtocolVersion.HTTP_1_1,
            body = ByteReadChannel(message.body),
            callContext = context,
        )
    }

    /** `GET <path>[ <etag>]`, or another method with the body on the next line. */
    private fun requestBytes(data: HttpRequestData): ByteArray {
        val line = "${data.method.value} ${data.url.encodedPathAndQuery}"
        val etag = data.headers[HttpHeaders.IfNoneMatch]?.let { " $it" }.orEmpty()
        if (data.method == HttpMethod.Get) return (line + etag).encodeToByteArray()
        return "$line\n".encodeToByteArray() +
            ((data.body as? OutgoingContent.ByteArrayContent)?.bytes() ?: ByteArray(0))
    }

    /**
     * The board's header lines (the JSON API's answers come without a type: JSON), and how long the content may be
     * kept: pages are checked with their ETag each time, as over HTTP, but scripts, styles and icons only after
     * [FILE_LIFETIME], because every check is a round trip over BLE and every settings page loads them. Content without
     * an ETag isn't kept.
     */
    private fun responseHeaders(message: BleMessage, path: String): Headers = Headers.build {
        message.headers.forEach { (name, value) -> append(name, value) }
        if (!contains(HttpHeaders.ContentType) && path.startsWith("/json")) {
            append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        }
        val cacheControl = when {
            !contains(HttpHeaders.ETag) -> "no-store"
            FILE_TYPES.any { path.endsWith(it) } -> "max-age=${FILE_LIFETIME.inWholeSeconds}"
            else -> "no-cache"
        }
        append(HttpHeaders.CacheControl, cacheControl)
    }

    companion object {
        /** The MAC address of the device a request is for. */
        val DEVICE_MAC = AttributeKey<String>("WledDeviceMac")

        /** Optional: gets the percentage sent of a firmware update ([BleConnection.request]). */
        val ON_PROGRESS = AttributeKey<(Int) -> Unit>("WledProgress")

        private val FILE_TYPES = listOf(".js", ".css", ".ico")
        private val FILE_LIFETIME = 10.minutes
    }
}

/**
 * A client over [BleHttpEngine] that keeps web pages and files in memory ([HttpCache]): it sends their ETag with a
 * later request, and uses what it kept when the board answers 304. One client serves all devices.
 */
fun bleHttpClient(request: BleRequest): HttpClient {
    val cache = CacheStorage.Unlimited()
    var version: String? = null // The ETag: a board has the same one for all its pages and files
    val engine = BleHttpEngine { mac, data, onProgress ->
        val message = request(mac, data, onProgress)
        val etag = message?.headers?.get("etag")
        if (etag != null && etag != version) cache.clear() // Firmware update, uploaded file, or another board
        version = etag ?: version
        message
    }
    return HttpClient(engine) { install(HttpCache) { publicStorage(cache) } }
}
