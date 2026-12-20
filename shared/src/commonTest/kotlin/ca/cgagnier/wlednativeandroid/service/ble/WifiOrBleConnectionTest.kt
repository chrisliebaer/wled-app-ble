package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WifiOrBleConnectionTest {

    private class FakeWifi : DeviceConnection {
        override val status = MutableStateFlow(WebsocketStatus.DISCONNECTED)
        override val incomingStateInfo = MutableSharedFlow<DeviceStateInfo>()
        override val failedConnectAttempts = MutableStateFlow(0)
        val sentStates = mutableListOf<State>()
        var paused = false

        override fun connect() = Unit
        override fun pause() {
            paused = true
        }
        override fun resume() {
            paused = false
        }
        override fun destroy() = Unit
        override suspend fun sendState(state: State): Boolean {
            sentStates += state
            return status.value == WebsocketStatus.CONNECTED
        }
    }

    private val stateInfo = DeviceStateInfo.createMock(name = "Porch", version = "0.15.0", brightness = 90)
    private val wifi = FakeWifi()
    private val ble = FakeBleConnection(
        answers = mapOf("GET /json/si" to BleMessage(BleProtocol.STATUS_OK, encode(stateInfo).encodeToByteArray())),
    )

    private fun encode(value: DeviceStateInfo) = defaultJson.encodeToString(DeviceStateInfo.serializer(), value)

    private fun TestScope.connection(withWifi: Boolean = true, withBle: Boolean = true, isBleWanted: Boolean = true) =
        WifiOrBleConnection(
            wifi = wifi.takeIf { withWifi },
            ble = ble.takeIf { withBle },
            json = defaultJson,
            scope = CoroutineScope(backgroundScope.coroutineContext),
        ).also {
            if (isBleWanted) it.setBleWanted(true)
            runCurrent()
        }

    /** Wi-Fi failed often enough for BLE to take over, and BLE connected. */
    private fun TestScope.connectedOverBle(): WifiOrBleConnection = connection().also {
        wifi.failedConnectAttempts.value = 2
        runCurrent()
    }

    private val madeWifi = mutableListOf<String>()
    private fun factory() = WifiOrBleConnectionFactory(
        wifi = { address, _, _, _ ->
            madeWifi += address
            wifi
        },
        ble = { _, _ -> ble },
        json = defaultJson,
    )

    private fun TestScope.create(
        address: String,
        bleId: String?,
        preference: ConnectionPreference = ConnectionPreference.PreferWifi,
    ) = factory().createConnection(address, bleId, backgroundScope, preference)

    @Test
    fun withoutABleIdTheFactoryMakesTheWifiConnection() = runTest {
        assertSame(
            wifi,
            create("192.168.1.50", null),
        )
    }

    @Test
    fun withABleIdTheFactoryMakesAWifiOrBleConnection() = runTest {
        assertIs<WifiOrBleConnection>(
            create("192.168.1.50", BLE_ID),
        )
    }

    @Test
    fun withoutAnAddressTheFactoryMakesNoWifiConnection() = runTest {
        create("", BLE_ID)

        assertEquals(emptyList(), madeWifi)
    }

    @Test
    fun withBluetoothOnlyTheFactoryMakesNoWifiConnection() = runTest {
        create("192.168.1.50", BLE_ID, ConnectionPreference.BluetoothOnly)

        assertEquals(emptyList(), madeWifi)
    }

    @Test
    fun twoFailedWifiAttemptsConnectBle() = runTest {
        connectedOverBle()

        assertEquals(1, ble.connectCalls)
    }

    @Test
    fun aBoardSeenNearbyConnectsBleWithoutWaitingForWifi() = runTest {
        val connection = connection()

        connection.onBleSeenNearby(isBusy = false)
        runCurrent()

        assertEquals(1, ble.connectCalls)
    }

    @Test
    fun aBoardUsedByAnotherPhoneIsntTriedUntilItIsFree() = runTest {
        val connection = connection()
        connection.onBleSeenNearby(isBusy = true)
        wifi.failedConnectAttempts.value = 5
        runCurrent()
        assertEquals(0, ble.connectCalls)

        connection.onBleSeenNearby(isBusy = false)
        runCurrent()

        assertEquals(1, ble.connectCalls)
    }

    @Test
    fun runningAttemptsStopWhenAnotherPhoneUsesTheBoard() = runTest {
        ble.connectResult = BleStatus.DISCONNECTED
        val connection = connection()
        connection.onBleSeenNearby(isBusy = false)
        runCurrent()

        connection.onBleSeenNearby(isBusy = true)
        advanceTimeBy(60.seconds)

        assertEquals(1, ble.connectCalls)
    }

    @Test
    fun aBoardSeenNearbyWhileWifiIsConnectedStaysOnWifi() = runTest {
        val connection = connection()
        wifi.status.value = WebsocketStatus.CONNECTED
        runCurrent()

        connection.onBleSeenNearby(isBusy = false)
        runCurrent()

        assertEquals(0, ble.connectCalls)
    }

    @Test
    fun aBoardSeenNearbyIsOnlyConnectedOnceItIsNeeded() = runTest {
        val connection = connection(isBleWanted = false)
        connection.onBleSeenNearby(isBusy = false)
        wifi.failedConnectAttempts.value = 5
        runCurrent()
        assertEquals(0, ble.connectCalls)

        connection.setBleWanted(true)
        runCurrent()

        assertEquals(1, ble.connectCalls)
    }

    @Test
    fun bleIsDroppedWhenItIsNoLongerNeeded() = runTest {
        val connection = connectedOverBle()

        connection.setBleWanted(false)
        runCurrent()

        assertEquals(WebsocketStatus.DISCONNECTED, connection.status.value)
        assertEquals(1, ble.disconnectCalls)
        assertEquals(ConnectionLink(), connection.link.value)
    }

    @Test
    fun aStateSentToABoardNearbyWaitsForTheConnection() = runTest {
        val connection = connection(isBleWanted = false)
        ble.answers = ble.answers + ("POST /json/si" to BleMessage(BleProtocol.STATUS_OK, ByteArray(0)))
        connection.onBleSeenNearby(isBusy = false)
        connection.setBleWanted(true)

        connection.sendState(State(isOn = true))

        assertEquals(WebsocketStatus.CONNECTED, connection.status.value)
        assertTrue(ble.requests.any { it.startsWith("POST /json/si") })
    }

    @Test
    fun oneFailedWifiAttemptDoesNotConnectBle() = runTest {
        connection()

        wifi.failedConnectAttempts.value = 1
        runCurrent()

        assertEquals(0, ble.connectCalls)
    }

    @Test
    fun withoutAnAddressConnectUsesBle() = runTest {
        val connection = connection(withWifi = false)

        connection.connect()
        runCurrent()

        assertEquals(1, ble.connectCalls)
    }

    @Test
    fun overBleTheStateAndInfoComeFromTheStateInfoRequest() = runTest {
        val received = mutableListOf<DeviceStateInfo>()
        val connection = connection()
        backgroundScope.launch { connection.incomingStateInfo.toList(received) }
        runCurrent()

        wifi.failedConnectAttempts.value = 2
        runCurrent()

        assertEquals(listOf(stateInfo), received)
    }

    @Test
    fun blePushesCarryStateAndInfo() = runTest {
        val connection = connectedOverBle()
        val received = mutableListOf<DeviceStateInfo>()
        backgroundScope.launch { connection.incomingStateInfo.toList(received) }
        runCurrent()
        val pushed = DeviceStateInfo.createMock(name = "Porch", version = "0.15.0", brightness = 20)

        ble.siMessages.emit(BleMessage(BleProtocol.STATUS_OK, encode(pushed).encodeToByteArray()))
        runCurrent()

        assertEquals(listOf(pushed), received)
    }

    @Test
    fun anOpenPageGetsTheStateReadOnConnecting() = runTest {
        val connection = connection(isBleWanted = false)
        val updates = mutableListOf<String>()
        backgroundScope.launch { connection.bleUpdates.collect { updates += it.bodyText() } }
        runCurrent()

        connection.setBleWanted(true)
        wifi.failedConnectAttempts.value = 2
        runCurrent()

        assertEquals(listOf(encode(stateInfo)), updates)
    }

    @Test
    fun overBleRequestsGoToTheBoard() = runTest {
        val connection = connectedOverBle()

        assertEquals(encode(stateInfo), connection.requestOverBle("GET /json/si".encodeToByteArray())?.bodyText())
    }

    @Test
    fun aRequestRightAfterAPauseWaitsForTheConnection() = runTest {
        val connection = connectedOverBle()
        connection.pause()
        runCurrent()
        ble.connectGate = CompletableDeferred()
        connection.resume()
        val answer = async { connection.requestOverBle("GET /json/si".encodeToByteArray()) }
        runCurrent()
        assertFalse(answer.isCompleted)

        ble.connectGate?.complete(Unit)

        assertEquals(encode(stateInfo), answer.await()?.bodyText())
    }

    @Test
    fun aRequestGivesUpWhenTheConnectionDoesntComeBack() = runTest {
        val connection = connectedOverBle()
        connection.pause()
        runCurrent()

        assertNull(connection.requestOverBle("GET /json/si".encodeToByteArray()))
    }

    @Test
    fun withoutBleConnectedRequestsOverBleGetNoAnswer() = runTest {
        val connection = connection()

        assertNull(connection.requestOverBle("GET /json/si".encodeToByteArray()))
    }

    @Test
    fun overBleTheStatusIsConnected() = runTest {
        val connection = connectedOverBle()

        assertEquals(WebsocketStatus.CONNECTED, connection.status.value)
    }

    @Test
    fun overBleTheLinkIsBleWithItsSignal() = runTest {
        val connection = connectedOverBle()

        assertEquals(ConnectionLink(transport = DeviceTransport.BLE, bleRssi = -62), connection.link.value)
    }

    @Test
    fun theBleSignalIsReadAgainAfterTheInterval() = runTest {
        val connection = connectedOverBle()
        ble.rssi = -80

        advanceTimeBy(5.seconds + 1.seconds)

        assertEquals(-80, connection.link.value.bleRssi)
    }

    @Test
    fun overBleStatesAreWrittenToTheBoard() = runTest {
        val connection = connectedOverBle()
        val request = "POST /json/si\n{\"on\":true}"
        ble.answers += request to BleMessage(BleProtocol.STATUS_OK, ByteArray(0))

        assertTrue(connection.sendState(State(isOn = true)))
        assertEquals(request, ble.requests.last())
    }

    @Test
    fun aStateTheBoardRefusesIsReportedAsNotSent() = runTest {
        val connection = connectedOverBle()
        ble.answers += "POST /json/si\n{\"on\":true}" to BleMessage(BleProtocol.STATUS_BUSY, ByteArray(0))

        assertFalse(connection.sendState(State(isOn = true)))
    }

    @Test
    fun whileWifiIsConnectedStatesGoOverWifi() = runTest {
        val connection = connection()
        wifi.status.value = WebsocketStatus.CONNECTED
        runCurrent()

        connection.sendState(State(isOn = true))

        assertEquals(listOf(State(isOn = true)), wifi.sentStates)
    }

    @Test
    fun wifiConnectingDropsBle() = runTest {
        connectedOverBle()

        wifi.status.value = WebsocketStatus.CONNECTED
        runCurrent()

        assertEquals(1, ble.disconnectCalls)
    }

    @Test
    fun wifiConnectingPutsTheLinkBackOnWifi() = runTest {
        val connection = connectedOverBle()

        wifi.status.value = WebsocketStatus.CONNECTED
        runCurrent()

        assertEquals(ConnectionLink(), connection.link.value)
    }

    @Test
    fun aLostBleLinkStaysOnBleWithoutASignal() = runTest {
        val connection = connectedOverBle()

        ble.status.value = BleStatus.DISCONNECTED
        runCurrent()

        assertEquals(WebsocketStatus.DISCONNECTED, connection.status.value)
        assertEquals(ConnectionLink(transport = DeviceTransport.BLE), connection.link.value)
    }

    @Test
    fun wifiConnectingAfterALostBleLinkPutsTheLinkBackOnWifi() = runTest {
        val connection = connectedOverBle()
        ble.status.value = BleStatus.DISCONNECTED
        runCurrent()

        wifi.status.value = WebsocketStatus.CONNECTED
        runCurrent()

        assertEquals(ConnectionLink(), connection.link.value)
    }

    @Test
    fun aFailedBleConnectionIsRetriedQuicklyAtFirst() = runTest {
        ble.connectResult = BleStatus.DISCONNECTED
        val connection = connection(withWifi = false)
        connection.connect()
        runCurrent()

        val attempts = listOf(200, 400, 800, 1600, 3200, 6400, 12800, 15000, 15000).map { millis ->
            advanceTimeBy(millis.milliseconds)
            runCurrent()
            ble.connectCalls
        }

        assertEquals(listOf(2, 3, 4, 5, 6, 7, 8, 9, 10), attempts)
    }

    /** Otherwise the board, which still reports this phone, would count as used by another one. */
    @Test
    fun betweenTwoAttemptsItIsStillConnectingOverBle() = runTest {
        ble.connectResult = BleStatus.DISCONNECTED
        val connection = connection(withWifi = false)
        assertEquals(1, ble.connectCalls)
        assertTrue(connection.isConnectingOverBle)

        ble.connectResult = BleStatus.CONNECTED
        advanceTimeBy(2.seconds)
        runCurrent()

        assertEquals(WebsocketStatus.CONNECTED, connection.status.value)
        assertFalse(connection.isConnectingOverBle)
    }

    @Test
    fun aBoardWithoutStateInfoIsDisconnected() = runTest {
        ble.answers = emptyMap()

        connectedOverBle()

        assertEquals(1, ble.disconnectCalls)
    }

    @Test
    fun aRefusedBleConnectionNeedsRePairing() = runTest {
        ble.connectResult = BleStatus.NOT_PAIRED

        val connection = connectedOverBle()

        assertTrue(connection.link.value.needsRePairing)
    }

    @Test
    fun aRefusedBleConnectionIsNotRetriedOnFurtherWifiFailures() = runTest {
        ble.connectResult = BleStatus.NOT_PAIRED
        connectedOverBle()

        wifi.failedConnectAttempts.value = 3
        advanceTimeBy(15.seconds + 1.seconds)

        assertEquals(1, ble.connectCalls)
    }

    @Test
    fun connectRetriesARefusedBleConnection() = runTest {
        ble.connectResult = BleStatus.NOT_PAIRED
        val connection = connectedOverBle()

        connection.connect()
        runCurrent()

        assertEquals(2, ble.connectCalls)
    }

    @Test
    fun pauseDropsBle() = runTest {
        val connection = connectedOverBle()

        connection.pause()
        runCurrent()

        assertFalse(connection.status.value == WebsocketStatus.CONNECTED)
    }

    @Test
    fun pauseKeepsTheBleLink() = runTest {
        val connection = connectedOverBle()

        connection.pause()
        runCurrent()

        assertEquals(DeviceTransport.BLE, connection.link.value.transport)
    }

    @Test
    fun resumeAfterBleReconnectsBleRightAway() = runTest {
        val connection = connectedOverBle()
        connection.pause()
        runCurrent()

        connection.resume()
        runCurrent()

        assertEquals(2, ble.connectCalls)
    }

    @Test
    fun resumeAfterWifiDoesNotConnectBle() = runTest {
        val connection = connection()
        connection.pause()

        connection.resume()
        runCurrent()

        assertEquals(0, ble.connectCalls)
    }

    @Test
    fun wifiStateInfoIsPassedOn() = runTest {
        val connection = connection()
        val received = mutableListOf<DeviceStateInfo>()
        backgroundScope.launch { connection.incomingStateInfo.toList(received) }
        runCurrent()

        wifi.incomingStateInfo.emit(stateInfo)
        runCurrent()

        assertEquals(listOf(stateInfo), received)
    }

    private companion object {
        const val BLE_ID = "9C:13:9E:BA:75:02"
        const val PATCH = """{"on":true,"v":true}"""
    }
}
