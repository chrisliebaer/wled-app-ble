package ca.cgagnier.wlednativeandroid.ui.components

import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.ble.bleHttpClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BlePageBridgeTest {

    private val sent = mutableListOf<String>()
    private val client = bleHttpClient { _, line ->
        sent += line
        BleMessage(BleProtocol.STATUS_OK, """{"state":{}}""".encodeToByteArray())
    }
    private val loader = BlePageLoader(client, "aabbccddeeff")

    private suspend fun reply(message: String, withLoader: Boolean = true): JsonObject =
        Json.parseToJsonElement(BlePageBridge().answer(message, loader.takeIf { withLoader }).text).jsonObject

    @Test
    fun `a POST's body goes to the loader`() = runTest {
        reply("""{"id":1,"path":"/json/si","body":"{\"on\":true}"}""")

        assertEquals(listOf("POST /json/si\n{\"on\":true}"), sent)
    }

    @Test
    fun `the reply carries the request's id`() = runTest {
        assertEquals("7", reply("""{"id":7,"path":"/json/si","body":"{}"}""")["id"].toString())
    }

    @Test
    fun `the reply carries the loader's answer`() = runTest {
        val answer = reply("""{"id":1,"path":"/json/si","body":"{}"}""")

        assertEquals("""200 "{\"state\":{}}"""", "${answer["status"]} ${answer["body"]}")
    }

    @Test
    fun `an unreadable message is a bad request`() = runTest {
        assertEquals("400", reply("not json")["status"].toString())
    }

    @Test
    fun `without a loader the reply is service unavailable`() = runTest {
        assertEquals(
            "503",
            reply("""{"id":1,"path":"/json/si","body":"{}"}""", withLoader = false)["status"].toString(),
        )
    }
}
