package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.Sink
import okio.buffer
import okio.gzip
import okio.use
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlePageLoaderTest {

    private val sent = mutableListOf<String>()

    private fun loader(answer: BleMessage?): BlePageLoader {
        val client = bleHttpClient { _, data, _ ->
            sent += data.decodeToString()
            answer
        }
        return BlePageLoader(client, "aabbccddeeff")
    }

    private fun json(text: String) = BleMessage(BleProtocol.STATUS_OK, text.encodeToByteArray())

    private fun gzip(text: String): ByteArray = Buffer().also { out ->
        (out as Sink).gzip().buffer().use { it.writeUtf8(text) }
    }.readByteArray()

    private val page = BleMessage(
        BleProtocol.STATUS_OK,
        gzip("<html><head></head></html>"),
        mapOf("etag" to "1796845043-00-0000", "content-type" to "text/html", "content-encoding" to "gzip"),
    )

    @Test
    fun aGETIsSentAsARequestLine() = runTest {
        loader(page).load("GET", "/")

        assertEquals(listOf("GET /"), sent)
    }

    @Test
    fun aGzippedPageIsUnzipped() = runTest {
        assertEquals("<html><head></head></html>", loader(page).load("GET", "/iro.js").body.decodeToString())
    }

    @Test
    fun thePageGetsTheContentTypeFromItsHeaderLine() = runTest {
        assertEquals("text/html", loader(page).load("GET", "/").mimeType)
    }

    @Test
    fun aDownloadKeepsItsContentDisposition() = runTest {
        val disposition = "attachment; filename=\"presets.json\""
        val file = BleMessage(BleProtocol.STATUS_OK, ByteArray(1), mapOf("content-disposition" to disposition))

        val response = loader(file).load("GET", "/edit?func=download&path=%2Fpresets.json")

        assertEquals(disposition, response.disposition)
    }

    @Test
    fun jSONWithoutHeaderLinesIsServedAsJSON() = runTest {
        assertEquals("application/json", loader(json("{}")).load("GET", "/json/eff").mimeType)
    }

    @Test
    fun otherJSONIsPassedOnUnchanged() = runTest {
        assertEquals("""{"ws":1}""", loader(json("""{"ws":1}""")).load("GET", "/json/state").body.decodeToString())
    }

    @Test
    fun aStateChangeIsAppliedWithItsBody() = runTest {
        loader(json("{}")).load("POST", "/json/si", """{"on":true}""".encodeToByteArray())

        assertEquals(listOf("POST /json/si\n{\"on\":true}"), sent)
    }

    @Test
    fun aStateChangeIsAnsweredWithTheBoardSStateAndInfo() = runTest {
        val response = loader(json("""{"state":{},"info":{}}""")).load("POST", "/json/si", "{}".encodeToByteArray())

        assertEquals("""{"state":{},"info":{}}""", response.body.decodeToString())
    }

    @Test
    fun aStateChangeWithoutABodyIsABadRequest() = runTest {
        val response = loader(json("{}")).load("POST", "/json/si")

        assertEquals(BleProtocol.STATUS_BAD_REQUEST, response.status)
    }

    @Test
    fun aStateChangeCanBeLongerThanOneBLEWrite() = runTest {
        val preset = "a".repeat(BleProtocol.MAX_WRITE_LENGTH * 3)

        loader(json("{}")).load("POST", "/json/si", preset.encodeToByteArray())

        assertEquals(listOf("POST /json/si\n$preset"), sent)
    }

    @Test
    fun theSettingsPINIsSentWithItsBodyOnTheNextLine() = runTest {
        loader(json("{}")).load("POST", "/json/cfg", """{"pin":"1234","sv":false}""".encodeToByteArray())

        assertEquals(listOf("POST /json/cfg\n{\"pin\":\"1234\",\"sv\":false}"), sent)
    }

    @Test
    fun aRejectedSettingsPINIsPassedOn() = runTest {
        val unauthorized = BleMessage(401, ByteArray(0))

        assertEquals(
            401,
            loader(unauthorized).load("POST", "/json/cfg", """{"pin":"0000"}""".encodeToByteArray()).status,
        )
    }

    @Test
    fun settingsCanBeLongerThanOneBLEWrite() = runTest {
        val settings = "a".repeat(BleProtocol.MAX_WRITE_LENGTH * 3)

        loader(json("{}")).load("POST", "/json/cfg", settings.encodeToByteArray())

        assertEquals(listOf("POST /json/cfg\n$settings"), sent)
    }

    @Test
    fun aMethodTheBoardDoesnTTakeIsRefusedWithoutAskingIt() = runTest {
        val response = loader(json("{}")).load("PUT", "/json/si", "x".encodeToByteArray())

        assertEquals(BleProtocol.STATUS_METHOD_NOT_ALLOWED to emptyList<String>(), response.status to sent)
    }

    @Test
    fun noAnswerOverBLEIsServiceUnavailable() = runTest {
        assertEquals(BleProtocol.STATUS_BUSY, loader(null).load("GET", "/").status)
    }

    @Test
    fun anErrorWithoutAContentTypeIsTextNotADownload() = runTest {
        assertEquals("text/plain", loader(null).load("GET", "/settings").mimeType)
    }

    @Test
    fun theBoardSNotFoundIsPassedOn() = runTest {
        val notFound = BleMessage(BleProtocol.STATUS_NOT_FOUND, ByteArray(0))

        assertEquals(BleProtocol.STATUS_NOT_FOUND, loader(notFound).load("GET", "/nope").status)
    }

    @Test
    fun aStatusTheWebViewCanTTakeBecomesBadGateway() = runTest {
        val notModified = BleMessage(BleProtocol.STATUS_NOT_MODIFIED, ByteArray(0))

        assertEquals(502, loader(notModified).load("GET", "/").status)
    }

    @Test
    fun thePageAddressUsesTheMACAddressInLowerCase() {
        assertEquals("$BLE_PAGE_SCHEME://aabbccddeeff.wled-ble.invalid/", blePageUrl("AABBCCDDEEFF"))
    }

    @Test
    fun aBLEPageHostIsRecognized() {
        assertTrue(isBlePageHost("aabbccddeeff.wled-ble.invalid"))
    }

    @Test
    fun aDeviceSWiFiAddressIsNotABLEPageHost() {
        assertFalse(isBlePageHost("192.168.1.177"))
    }
}
