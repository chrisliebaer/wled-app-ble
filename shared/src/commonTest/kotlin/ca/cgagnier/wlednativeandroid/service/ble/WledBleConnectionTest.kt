package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WledBleConnectionTest {

    private val link = FakeBleLink()

    private fun connection(scope: CoroutineScope, createLink: (String) -> BleLink = { link }) =
        WledBleConnection(BLE_ID, scope, createLink, connectTimeout = 5.seconds)

    private suspend fun TestScope.connected(): WledBleConnection =
        connection(backgroundScope).also { assertEquals(BleStatus.CONNECTED, it.connect()) }

    private fun answerRequestsWith(body: String) {
        link.onWrite = { uuid, _ ->
            if (uuid == BleProtocol.REQUEST_CHARACTERISTIC_UUID) {
                link.notify(BleProtocol.REQUEST_CHARACTERISTIC_UUID, *boardMessage(body))
            }
        }
    }

    @Test
    fun rssiReadsTheConnectedLink() = runTest {
        link.rssi = -71

        assertEquals(-71, connected().rssi())
    }

    @Test
    fun rssiIsNullWhenNotConnected() = runTest {
        assertNull(connection(backgroundScope).rssi())
    }

    @Test
    fun rssiIsNullWhenTheReadFails() = runTest {
        link.rssiFailure = IllegalStateException("not connected")

        assertNull(connected().rssi())
    }

    @Test
    fun connectReturnsConnected() = runTest {
        assertEquals(BleStatus.CONNECTED, connection(backgroundScope).connect())
    }

    @Test
    fun connectChecksThatTheBoardAcceptsWrites() = runTest {
        connected()

        assertEquals(listOf(BleProtocol.REQUEST_CHARACTERISTIC_UUID to "\u0000"), link.writes)
    }

    @Test
    fun connectReturnsNotPairedWhenTheBoardRefusesEncryption() = runTest {
        link.connectFailure = BleNotPairedException()

        assertEquals(BleStatus.NOT_PAIRED, connection(backgroundScope).connect())
    }

    @Test
    fun connectReturnsNotPairedWhenWritingIsRefused() = runTest {
        link.writeFailure = BleNotPairedException()

        assertEquals(BleStatus.NOT_PAIRED, connection(backgroundScope).connect())
    }

    @Test
    fun connectReturnsDisconnectedWhenConnectingFails() = runTest {
        link.connectFailure = IllegalStateException("Bluetooth is off")

        assertEquals(BleStatus.DISCONNECTED, connection(backgroundScope).connect())
    }

    @Test
    fun connectReturnsDisconnectedWhenItTimesOut() = runTest {
        link.connectHangs = true

        assertEquals(BleStatus.DISCONNECTED, connection(backgroundScope).connect())
    }

    @Test
    fun connectReturnsDisconnectedWhenTheLinkCantBeCreated() = runTest {
        val connection = connection(backgroundScope) { throw NoSuchElementException("unknown peripheral") }

        assertEquals(BleStatus.DISCONNECTED, connection.connect())
    }

    @Test
    fun failedConnectClosesTheLink() = runTest {
        link.connectFailure = IllegalStateException("Bluetooth is off")

        connection(backgroundScope).connect()

        assertTrue(link.isClosed)
    }

    @Test
    fun siNotificationsAreAssembledIntoMessages() = runTest {
        val connection = connected()
        val body = """{"on":true,"bri":128}"""
        val message = async { connection.siMessages.first() }
        runCurrent()

        link.notify(BleProtocol.SI_CHARACTERISTIC_UUID, *boardMessage(body, chunkBody = 8))

        assertEquals(body, message.await().bodyText())
    }

    @Test
    fun requestReturnsTheAnswer() = runTest {
        val connection = connected()
        answerRequestsWith("""{"ver":"0.15.3"}""")

        val answer = connection.request("GET /json/info")

        assertEquals("""{"ver":"0.15.3"}""", answer?.bodyText())
    }

    @Test
    fun requestWritesTheLineToRequest() = runTest {
        val connection = connected()
        answerRequestsWith("{}")

        connection.request("GET /json/info")

        assertEquals(BleProtocol.REQUEST_CHARACTERISTIC_UUID to "GET /json/info", link.writes.last())
    }

    private suspend fun TestScope.writesFor(request: String): List<ByteArray> {
        val connection = connected()
        link.rawWrites.clear()
        connection.request(request, 1.seconds)
        return link.rawWrites.toList()
    }

    @Test
    fun aRequestThatFitsInOneWriteIsPlainText() = runTest {
        val request = "x".repeat(BleProtocol.MAX_WRITE_LENGTH)

        assertEquals(listOf(request), writesFor(request).map { it.decodeToString() })
    }

    @Test
    fun aLongRequestIsWrittenInChunks() = runTest {
        val request = (0 until 1200).joinToString("") { (it % 10).toString() }

        val writes = writesFor(request)

        assertEquals(listOf(495, 495, 219), writes.map { it.size })
        assertEquals(listOf(0x80, 0, 0, 0xB0, 0x04, 0, 0), writes[0].take(7).map { it.toInt() and 0xFF })
        assertEquals(listOf(0x00, 0x40), writes.drop(1).map { it[0].toInt() and 0xFF })
        val sent = writes[0].drop(7) + writes.drop(1).flatMap { it.drop(1) }
        assertEquals(request, sent.toByteArray().decodeToString())
    }

    @Test
    fun aLongRequestThatExactlyFillsItsWritesHasNoEmptyChunk() = runTest {
        assertEquals(listOf(495, 495), writesFor("x".repeat(488 + 494)).map { it.size })
    }

    @Test
    fun writesAreShorterWhenThePhoneAllowsLess() = runTest {
        link.maxWriteLength = 182

        assertEquals(listOf(182, 182, 45), writesFor("x".repeat(400)).map { it.size })
    }

    @Test
    fun onlyTheCheckWhileConnectingWaitsForAResponse() = runTest {
        connected().request("GET /json/info", timeout = 1.seconds)

        assertEquals(listOf("\u0000", "GET /json/info"), link.writes.map { it.second })
        assertEquals(listOf("GET /json/info"), link.writesWithoutResponse)
    }

    @Test
    fun requestReturnsNullWhenNoAnswerArrives() = runTest {
        val connection = connected()

        assertNull(connection.request("GET /json/info", timeout = 1.seconds))
    }

    @Test
    fun requestReturnsNullWhenTheWriteFails() = runTest {
        val connection = connected()
        link.writeFailure = IllegalStateException("gone")

        assertNull(connection.request("GET /json/info"))
    }

    @Test
    fun theConnectionIsFastDuringARequestAndForAMomentAfter() = runTest {
        answerRequestsWith("{}")
        connected().request("GET /json/si")
        assertEquals(listOf(true), link.speeds)

        advanceTimeBy(4.seconds)

        assertEquals(listOf(true, false), link.speeds)
    }

    @Test
    fun theConnectionStaysFastWhilePeekAsksForPictures() = runTest {
        answerRequestsWith("L")
        val connection = connected()

        repeat(20) {
            connection.request("GET /live")
            advanceTimeBy(1.seconds) // The longest time between two pictures
        }

        assertEquals(listOf(true), link.speeds)
    }

    @Test
    fun theConnectionSlowsDownAfterARequestWithoutAnAnswer() = runTest {
        connected().request("GET /json/si", timeout = 1.seconds)

        advanceTimeBy(4.seconds)

        assertEquals(listOf(true, false), link.speeds)
    }

    @Test
    fun requestReturnsNullWhenNotConnected() = runTest {
        assertNull(connection(backgroundScope).request("GET /json/info"))
    }

    @Test
    fun requestIgnoresAnAnswerLeftFromATimedOutRequest() = runTest {
        val connection = connected()
        connection.request("GET /json/state", timeout = 1.seconds)
        link.notify(BleProtocol.REQUEST_CHARACTERISTIC_UUID, *boardMessage("late state"))
        runCurrent()
        answerRequestsWith("info")

        assertEquals("info", connection.request("GET /json/info")?.bodyText())
    }

    @Test
    fun droppedLinkSetsStatusDisconnected() = runTest {
        val connection = connected()

        link.connected.value = false
        runCurrent()

        assertEquals(BleStatus.DISCONNECTED, connection.status.value)
    }

    @Test
    fun droppedLinkIsClosed() = runTest {
        connected()

        link.connected.value = false
        runCurrent()

        assertTrue(link.isClosed)
    }

    @Test
    fun disconnectSetsStatusDisconnected() = runTest {
        val connection = connected()

        connection.disconnect()

        assertEquals(BleStatus.DISCONNECTED, connection.status.value)
    }

    @Test
    fun disconnectClosesTheLink() = runTest {
        connected().disconnect()

        assertTrue(link.isClosed)
    }

    @Test
    fun connectAgainAfterADropUsesANewLink() = runTest {
        val links = mutableListOf<FakeBleLink>()
        val connection = connection(backgroundScope) { FakeBleLink().also(links::add) }
        connection.connect()
        links.first().connected.value = false
        runCurrent()

        assertEquals(BleStatus.CONNECTED, connection.connect())
        assertEquals(2, links.size)
    }

    private companion object {
        const val BLE_ID = "9C:13:9E:BA:75:02"
    }
}
