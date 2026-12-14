package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** [WifiOrBleConnection] with BLE preferred: Wi-Fi is only used while BLE can't reach the device. */
@OptIn(ExperimentalCoroutinesApi::class)
class BlePreferredConnectionTest {

    /** Connects as soon as it may. */
    private class ReachableWifi : DeviceConnection {
        override val status = MutableStateFlow(WebsocketStatus.DISCONNECTED)
        override val incomingStateInfo = MutableSharedFlow<DeviceStateInfo>()

        override fun connect() {
            status.value = WebsocketStatus.CONNECTED
        }
        override fun resume() = connect()
        override fun pause() {
            status.value = WebsocketStatus.DISCONNECTED
        }
        override fun destroy() = pause()
        override suspend fun sendState(state: State): Boolean = true
    }

    private val wifi = ReachableWifi()
    private val stateInfo = defaultJson.encodeToString(DeviceStateInfo.serializer(), DeviceStateInfo.createMock())
    private val ble = FakeBleConnection(
        answers = mapOf("GET /json/si" to BleMessage(BleProtocol.STATUS_OK, stateInfo.encodeToByteArray())),
    )

    private fun TestScope.connection(isBleWanted: Boolean) = WifiOrBleConnection(
        wifi = wifi,
        ble = ble,
        json = defaultJson,
        scope = CoroutineScope(backgroundScope.coroutineContext),
        isBlePreferred = true,
    ).also {
        it.setBleWanted(isBleWanted)
        it.connect()
        runCurrent()
    }

    private fun TestScope.assertWifi(expected: WebsocketStatus) {
        runCurrent()
        assertEquals(expected, wifi.status.value)
    }

    /** Seen in every scan, for longer than Wi-Fi is held back. */
    private fun TestScope.seeRepeatedly(connection: DeviceConnection) = repeat(5) {
        connection.onBleSeenNearby(isBusy = false)
        advanceTimeBy(5.seconds)
    }

    @Test
    fun whileTheBoardIsSeenNothingConnects() = runTest {
        val connection = connection(isBleWanted = false)

        seeRepeatedly(connection)

        assertWifi(WebsocketStatus.DISCONNECTED)
        assertEquals(0, ble.connectCalls)
    }

    @Test
    fun aBoardThatIsntSeenIsReachedOverWifi() = runTest {
        connection(isBleWanted = false)
        advanceTimeBy(9.seconds)
        assertWifi(WebsocketStatus.DISCONNECTED)

        advanceTimeBy(2.seconds)

        assertWifi(WebsocketStatus.CONNECTED)
    }

    @Test
    fun seeingTheBoardAgainEndsTheUseOfWifi() = runTest {
        val connection = connection(isBleWanted = false)
        advanceTimeBy(11.seconds)
        assertWifi(WebsocketStatus.CONNECTED)

        connection.onBleSeenNearby(isBusy = false)

        assertWifi(WebsocketStatus.DISCONNECTED)
    }

    @Test
    fun aConnectionOverBleStaysAlthoughWifiCouldConnect() = runTest {
        val connection = connection(isBleWanted = true)
        connection.onBleSeenNearby(isBusy = false)

        advanceTimeBy(60.seconds)

        assertWifi(WebsocketStatus.DISCONNECTED)
        assertEquals(WebsocketStatus.CONNECTED, connection.status.value)
        assertEquals(DeviceTransport.BLE, connection.link.value.transport)
    }

    @Test
    fun wifiIsUsedWhenBleDoesntConnectAlthoughTheBoardIsSeen() = runTest {
        ble.connectResult = BleStatus.DISCONNECTED
        val connection = connection(isBleWanted = true)

        seeRepeatedly(connection)

        assertWifi(WebsocketStatus.CONNECTED)
        assertEquals(DeviceTransport.WIFI, connection.link.value.transport)
    }

    @Test
    fun aPageThatFellBackToWifiStaysOnItUntilItIsClosed() = runTest {
        ble.connectResult = BleStatus.DISCONNECTED
        val connection = connection(isBleWanted = true)
        seeRepeatedly(connection)
        ble.connectResult = BleStatus.CONNECTED

        connection.onBleSeenNearby(isBusy = false)
        assertWifi(WebsocketStatus.CONNECTED)
        connection.setBleWanted(false)
        connection.onBleSeenNearby(isBusy = false)

        assertWifi(WebsocketStatus.DISCONNECTED)
    }

    @Test
    fun aBoardUsedByAnotherPhoneIsReachedOverWifiAndNotTriedOverBle() = runTest {
        for (isBleWanted in listOf(false, true)) {
            val connection = connection(isBleWanted)
            assertWifi(WebsocketStatus.DISCONNECTED)

            connection.onBleSeenNearby(isBusy = true)

            assertWifi(WebsocketStatus.CONNECTED)
            advanceTimeBy(60.seconds)
            assertEquals(0, ble.connectCalls)
            connection.pause()
        }
    }

    @Test
    fun aBoardThatWasntSeenYetIsntTriedOverBle() = runTest {
        connection(isBleWanted = true)

        advanceTimeBy(60.seconds)

        assertEquals(0, ble.connectCalls)
        assertWifi(WebsocketStatus.CONNECTED)
    }

    @Test
    fun wifiStaysWhenTheBoardRefusesBle() = runTest {
        ble.connectResult = BleStatus.NOT_PAIRED
        val connection = connection(isBleWanted = true)
        connection.onBleSeenNearby(isBusy = false)
        assertWifi(WebsocketStatus.CONNECTED)

        connection.setBleWanted(false)
        connection.onBleSeenNearby(isBusy = false)

        assertWifi(WebsocketStatus.CONNECTED)
    }

    @Test
    fun nothingConnectsOverWifiBeforeTheAppIsOpenedOrWhileItIsPaused() = runTest {
        val connection = WifiOrBleConnection(wifi, ble, defaultJson, backgroundScope, isBlePreferred = true)
        connection.setBleWanted(false)
        advanceTimeBy(30.seconds)
        assertWifi(WebsocketStatus.DISCONNECTED)

        connection.resume()
        advanceTimeBy(5.seconds)
        connection.pause()
        advanceTimeBy(30.seconds)

        assertWifi(WebsocketStatus.DISCONNECTED)
    }
}
