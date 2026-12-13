package ca.cgagnier.wlednativeandroid.service.ble

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.util.AttributeKey
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import org.koin.core.qualifier.named
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The [bleHttpClient] in Koin; the unnamed `HttpClient` is the Wi-Fi one. */
val BLE_HTTP_CLIENT = named("bleHttpClient")

/** How long one file of the page may take over BLE: the 40 KB page needs ~2,000 notifications at the smallest MTU. */
internal val BLE_HTTP_TIMEOUT: Duration = 60.seconds

/**
 * Sends a Ktor client's requests over BLE ([BleProtocol], Request characteristic) instead of a network: the request's
 * [DEVICE_MAC] says to which board, its URL only counts for the path. Requests take text bodies only, and must fit in
 * one BLE write (otherwise 413). Without an answer (BLE dropped, timeout), the response is 503.
 *
 * @param request Sends a request line to a board over BLE; null when there is no answer.
 */
class BleHttpEngine(private val request: suspend (mac: String, line: String) -> BleMessage?) :
    HttpClientEngineBase("wled-ble") {

    override val config = HttpClientEngineConfig()

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val context = callContext()
        val line = requestLine(data)
        val message = when {
            line.encodeToByteArray().size > BleProtocol.MAX_WRITE_LENGTH ->
                BleMessage(HttpStatusCode.PayloadTooLarge.value, ByteArray(0))

            else -> request(data.attributes[DEVICE_MAC], line) ?: BleMessage(BleProtocol.STATUS_BUSY, ByteArray(0))
        }
        return HttpResponseData(
            statusCode = HttpStatusCode.fromValue(message.status),
            requestTime = GMTDate(),
            headers = responseHeaders(message),
            version = HttpProtocolVersion.HTTP_1_1,
            body = ByteReadChannel(message.body),
            callContext = context,
        )
    }

    /** `GET <path>[ <etag>]`, or another method with the body on the next line. */
    private fun requestLine(data: HttpRequestData): String {
        val line = "${data.method.value} ${data.url.encodedPathAndQuery}"
        if (data.method != HttpMethod.Get) return line + "\n" + (data.body as? TextContent)?.text.orEmpty()
        return data.headers[HttpHeaders.IfNoneMatch]?.let { "$line $it" } ?: line
    }

    /** The board's header lines; only content with an ETag may be kept, and it's checked each time, as over HTTP. */
    private fun responseHeaders(message: BleMessage): Headers = Headers.build {
        message.headers.forEach { (name, value) -> append(name, value) }
        append(HttpHeaders.CacheControl, if (contains(HttpHeaders.ETag)) "no-cache" else "no-store")
    }

    companion object {
        /** The MAC address of the device a request is for. */
        val DEVICE_MAC = AttributeKey<String>("WledDeviceMac")
    }
}

/**
 * A client over [BleHttpEngine] that keeps web pages and files in memory ([HttpCache]): it sends their ETag with the
 * next request, and uses what it kept when the board answers 304. One client serves all devices.
 */
fun bleHttpClient(request: suspend (mac: String, line: String) -> BleMessage?): HttpClient =
    HttpClient(BleHttpEngine(request)) { install(HttpCache) }
