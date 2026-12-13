package ca.cgagnier.wlednativeandroid.service.ble

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BleHttpEngineTest {

    private val sent = mutableListOf<String>()
    private var etag = "1"
    private var locked = false

    /** Answers like the board: 304 for the current ETag, the PIN page (401) while locked, JSON without an ETag. */
    private val client = bleHttpClient { mac, data, _ ->
        val line = data.decodeToString()
        sent += "$mac $line"
        val (_, path, known) = line.split(' ') + ""
        val headers = mapOf("etag" to etag, "content-type" to "text/html")
        when {
            path.startsWith("/json") -> message(200, "{}")
            locked -> message(401, "PIN page")
            known == etag -> BleMessage(304, ByteArray(0), mapOf("etag" to etag))
            else -> message(200, "$path version $etag", headers)
        }
    }

    private fun message(status: Int, text: String, headers: Map<String, String> = emptyMap()) =
        BleMessage(status, text.encodeToByteArray(), headers)

    private fun HttpRequestBuilder.device(mac: String) = attributes.put(BleHttpEngine.DEVICE_MAC, mac)

    private suspend fun get(path: String, mac: String = "aa"): HttpResponse =
        client.get("http://$mac.invalid$path") { device(mac) }

    @Test
    fun aRequestGoesToItsDeviceWithPathAndQuery() = runTest {
        get("/json/palx?page=2", mac = "bb")

        assertEquals(listOf("bb GET /json/palx?page=2"), sent)
    }

    @Test
    fun theHeaderLinesBecomeHeaders() = runTest {
        assertEquals("text/html", get("/").headers[HttpHeaders.ContentType])
    }

    @Test
    fun aKeptPageIsUsedWhenTheBoardSaysItsCurrent() = runTest {
        get("/settings/ui")
        val again = get("/settings/ui")

        assertEquals("200 /settings/ui version 1", "${again.status.value} ${again.bodyAsText()}")
        assertEquals(listOf("aa GET /settings/ui", "aa GET /settings/ui 1"), sent)
    }

    @Test
    fun aKeptScriptIsUsedWithoutAskingTheBoard() = runTest {
        get("/settings/common.js")
        etag = "2"

        assertEquals("/settings/common.js version 1", get("/settings/common.js").bodyAsText())
        assertEquals(listOf("aa GET /settings/common.js"), sent)
    }

    @Test
    fun aKeptScriptIsDroppedWhenAPageHasANewETag() = runTest {
        get("/settings/common.js")
        etag = "2"

        get("/settings/ui")

        assertEquals("/settings/common.js version 2", get("/settings/common.js").bodyAsText())
    }

    @Test
    fun aKeptScriptStaysWhenAPageHasTheSameETag() = runTest {
        get("/settings/common.js")
        repeat(2) { get("/settings/ui") }
        sent.clear()

        get("/settings/common.js")

        assertEquals(emptyList(), sent)
    }

    @Test
    fun aGeneratedScriptWithoutETagIsAlwaysSentInFull() = runTest {
        repeat(2) { get("/json/s.js?p=0") }

        assertEquals(2, sent.size)
    }

    @Test
    fun aNewVersionReplacesTheKeptPage() = runTest {
        get("/")
        etag = "2"

        assertEquals("/ version 2", get("/").bodyAsText())
    }

    @Test
    fun aLockedPageShowsThePinPageInsteadOfTheKeptPage() = runTest {
        get("/settings/ui")
        locked = true

        val answer = get("/settings/ui")

        assertEquals("401 PIN page", "${answer.status.value} ${answer.bodyAsText()}")
    }

    @Test
    fun aKeptPageIsNotUsedForAnotherDevice() = runTest {
        get("/", mac = "aa")
        get("/", mac = "bb")

        assertEquals(listOf("aa GET /", "bb GET /"), sent)
    }

    @Test
    fun contentWithoutETagIsAlwaysSentInFull() = runTest {
        repeat(2) { get("/json/cfg") }

        assertEquals(List(2) { "aa GET /json/cfg" }, sent)
    }

    @Test
    fun aPostHasItsBodyOnTheNextLine() = runTest {
        client.post("http://aa.invalid/json/cfg") {
            device("aa")
            setBody("{}")
        }

        assertEquals(listOf("aa POST /json/cfg\n{}"), sent)
    }

    @Test
    fun aBinaryBodyIsSentUnchanged() = runTest {
        val body = ByteArray(256) { it.toByte() }
        var received = ByteArray(0)
        val client = bleHttpClient { _, data, _ ->
            received = data
            message(200, "")
        }

        client.post("http://aa.invalid/upload?name=a%20b.bin") {
            device("aa")
            setBody(body)
        }

        assertEquals(("POST /upload?name=a%20b.bin\n".encodeToByteArray() + body).toList(), received.toList())
    }

    @Test
    fun theProgressIsPassedOn() = runTest {
        val progress = mutableListOf<Int>()
        val client = bleHttpClient { _, _, onProgress ->
            onProgress(42)
            message(200, "")
        }

        client.post("http://aa.invalid/update") {
            device("aa")
            attributes.put(BleHttpEngine.ON_PROGRESS) { progress += it }
        }

        assertEquals(listOf(42), progress)
    }

    @Test
    fun noAnswerIsServiceUnavailable() = runTest {
        val answer = bleHttpClient { _, _, _ -> null }.get("http://aa.invalid/") { device("aa") }

        assertEquals(503, answer.status.value)
    }
}
