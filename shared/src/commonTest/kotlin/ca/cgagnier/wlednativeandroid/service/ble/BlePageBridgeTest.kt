package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class BlePageBridgeTest {

    private val sent = mutableListOf<String>()
    private val client = bleHttpClient { _, data, onProgress ->
        sent += data.decodeToString()
        onProgress(42)
        BleMessage(BleProtocol.STATUS_OK, """{"state":{}}""".encodeToByteArray())
    }
    private val loader = BlePageLoader(client, "aabbccddeeff")

    private suspend fun reply(message: String, withLoader: Boolean = true): JsonObject =
        Json.parseToJsonElement(BlePageBridge().answer(message, loader.takeIf { withLoader }).text).jsonObject

    @Test
    fun aPOSTSBodyGoesToTheLoader() = runTest {
        reply("""{"id":1,"path":"/json/si","body":"{\"on\":true}"}""")

        assertEquals(listOf("POST /json/si\n{\"on\":true}"), sent)
    }

    @Test
    fun anUploadSBase64ContentIsSentAsBytes() = runTest {
        reply("""{"id":1,"path":"/upload?name=a.txt","data":"aGVsbG8="}""")

        assertEquals(listOf("POST /upload?name=a.txt\nhello"), sent)
    }

    @Test
    fun theProgressOfAnUpdateGoesToThePage() = runTest {
        val progress = mutableListOf<String>()

        val request = """{"id":1,"path":"/update?skipValidation=","data":"aGVsbG8="}"""
        BlePageBridge().answer(request, loader) { progress += it }

        assertEquals(listOf("""{"progress":42}"""), progress)
    }

    @Test
    fun theReplyCarriesTheRequestSId() = runTest {
        assertEquals("7", reply("""{"id":7,"path":"/json/si","body":"{}"}""")["id"].toString())
    }

    @Test
    fun theReplyCarriesTheLoaderSAnswer() = runTest {
        val answer = reply("""{"id":1,"path":"/json/si","body":"{}"}""")

        assertEquals("""200 "{\"state\":{}}"""", "${answer["status"]} ${answer["body"]}")
    }

    @Test
    fun anUnreadableMessageIsABadRequest() = runTest {
        assertEquals("400", reply("not json")["status"].toString())
    }

    @Test
    fun withoutALoaderTheReplyIsServiceUnavailable() = runTest {
        assertEquals(
            "503",
            reply("""{"id":1,"path":"/json/si","body":"{}"}""", withLoader = false)["status"].toString(),
        )
    }

    @Test
    fun theBoardSUpdatesArePassedOnAsText() = runTest {
        val updates = flowOf(BleMessage(BleProtocol.STATUS_OK, """{"state":{}}""".encodeToByteArray()))

        val sent = BlePageBridge().updates(BlePageLoader(client, "aabbccddeeff", updates)).toList()

        assertEquals(listOf("""{"update":"{\"state\":{}}"}"""), sent)
    }

    @Test
    fun theMessagesAfterAnUpdateAreItsProgressAndTheReply() = runTest {
        val request = """{"id":1,"path":"/update?skipValidation=","data":"aGVsbG8="}"""

        val messages = BlePageBridge().messages(request, loader).toList()

        assertEquals(listOf("progress", "id"), messages.map { Json.parseToJsonElement(it).jsonObject.keys.first() })
    }

    @Test
    fun theMessagesAfterAnUpdatesRequestAreTheBoardSUpdates() = runTest {
        val updates = flowOf(BleMessage(BleProtocol.STATUS_OK, """{"state":{}}""".encodeToByteArray()))

        val messages = BlePageBridge().messages(BLE_UPDATES_REQUEST, BlePageLoader(client, "aabbccddeeff", updates))

        assertEquals(listOf("""{"update":"{\"state\":{}}"}"""), messages.toList())
    }

    @Test
    fun withoutALoaderThereAreNoUpdates() = runTest {
        assertEquals(emptyList<String>(), BlePageBridge().updates(null).toList())
    }
}
