package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceConnection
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** [WifiOrBleConnection] when the board tells over BLE whether it is connected to a network. */
@OptIn(ExperimentalCoroutinesApi::class)
class WifiRetriesTest {

    private class FakeWifi : DeviceConnection {
        override val status = MutableStateFlow(WebsocketStatus.DISCONNECTED)
        override val incomingStateInfo = MutableSharedFlow<DeviceStateInfo>()
        override val failedConnectAttempts = MutableStateFlow(0)
        var isTrying = false

        /** Attempts made at once, without waiting for the next regular one. */
        var immediateAttempts = 0
        var hasOtherWay = false

        override fun connect() {
            isTrying = true
            immediateAttempts++
        }
        override fun resume() = connect()
        override fun pause() {
            isTrying = false
        }
        override fun destroy() = pause()
        override fun setReachedOtherwise(isReached: Boolean) {
            hasOtherWay = isReached
        }
        override suspend fun sendState(state: State): Boolean = false
    }

    private val wifi = FakeWifi()
    private val ble = FakeBleConnection()

    private fun info(ipAddress: String?): BleMessage {
        val mock = DeviceStateInfo.createMock()
        val stateInfo = mock.copy(info = mock.info.copy(ipAddress = ipAddress))
        val body = defaultJson.encodeToString(DeviceStateInfo.serializer(), stateInfo)
        return BleMessage(BleProtocol.STATUS_OK, body.encodeToByteArray())
    }

    private fun TestScope.connection(isBleWanted: Boolean = false) = WifiOrBleConnection(
        wifi = wifi,
        ble = ble,
        json = defaultJson,
        scope = CoroutineScope(backgroundScope.coroutineContext),
    ).also {
        it.setBleWanted(isBleWanted)
        it.connect()
        runCurrent()
        wifi.immediateAttempts = 0
    }

    private fun TestScope.connectedOverBle(ipAddress: String?): WifiOrBleConnection {
        ble.answers = mapOf("GET /json/si" to info(ipAddress))
        return connection(isBleWanted = true).also {
            it.onBleSeenNearby(isBusy = false)
            runCurrent()
            assertEquals(WebsocketStatus.CONNECTED, it.status.value)
        }
    }

    private suspend fun TestScope.push(ipAddress: String?) {
        ble.siMessages.emit(info(ipAddress))
        runCurrent()
    }

    @Test
    fun overBleWifiIsntTriedWhileTheBoardHasNone() = runTest {
        connectedOverBle(ipAddress = "")

        assertFalse(wifi.isTrying)
    }

    @Test
    fun overBleWifiIsTriedAtOnceWhenTheBoardGetsAnAddress() = runTest {
        connectedOverBle(ipAddress = "")

        push("192.168.1.50")

        assertTrue(wifi.isTrying)
        assertEquals(1, wifi.immediateAttempts)
    }

    @Test
    fun furtherPushesWithAnAddressDontTryAgain() = runTest {
        connectedOverBle(ipAddress = "192.168.1.50")
        wifi.immediateAttempts = 0

        repeat(3) { push("192.168.1.50") }

        assertTrue(wifi.isTrying)
        assertEquals(0, wifi.immediateAttempts)
    }

    @Test
    fun overBleWifiStopsWhenTheBoardLosesItsAddress() = runTest {
        connectedOverBle(ipAddress = "192.168.1.50")

        push("")

        assertFalse(wifi.isTrying)
    }

    @Test
    fun aBoardThatDoesntTellItsAddressChangesNothing() = runTest {
        connectedOverBle(ipAddress = null)

        assertTrue(wifi.isTrying)
        assertEquals(0, wifi.immediateAttempts)
    }

    @Test
    fun wifiIsTriedLessOftenOnlyWhileBleIsConnected() = runTest {
        connectedOverBle(ipAddress = "192.168.1.50")
        assertTrue(wifi.hasOtherWay)

        ble.connectResult = BleStatus.DISCONNECTED
        ble.status.value = BleStatus.DISCONNECTED
        runCurrent()

        assertFalse(wifi.hasOtherWay)
    }

    @Test
    fun losingBleTriesWifiAtOnce() = runTest {
        connectedOverBle(ipAddress = "")

        ble.connectResult = BleStatus.DISCONNECTED
        ble.status.value = BleStatus.DISCONNECTED
        runCurrent()

        assertTrue(wifi.isTrying)
    }

    @Test
    fun pausingStopsWifiAlthoughBleIsLostWithIt() = runTest {
        val connection = connectedOverBle(ipAddress = "192.168.1.50")

        connection.pause()
        runCurrent()

        assertFalse(wifi.isTrying)
    }

    @Test
    fun aBoardSeenWithoutWifiIsntTriedOverWifi() = runTest {
        connection().onBleSeenNearby(isBusy = false, hasWifi = false)

        assertFalse(wifi.isTrying)
    }

    @Test
    fun aBoardSeenGettingWifiIsTriedOnceAtOnce() = runTest {
        val connection = connection()
        connection.onBleSeenNearby(isBusy = false, hasWifi = false)

        repeat(3) { connection.onBleSeenNearby(isBusy = false, hasWifi = true) }

        assertEquals(1, wifi.immediateAttempts)
    }

    @Test
    fun aBoardNoLongerSeenIsTriedOverWifiAgain() = runTest {
        connection().onBleSeenNearby(isBusy = false, hasWifi = false)

        advanceTimeBy(21.seconds)

        assertTrue(wifi.isTrying)
    }

    @Test
    fun aBoardStillSeenWithoutWifiStaysUntried() = runTest {
        val connection = connection()

        repeat(5) {
            connection.onBleSeenNearby(isBusy = false, hasWifi = false)
            advanceTimeBy(10.seconds)
        }

        assertFalse(wifi.isTrying)
    }

    @Test
    fun aBoardSeenWhileTheAppIsPausedStartsNothing() = runTest {
        val connection = connection()
        connection.pause()

        connection.onBleSeenNearby(isBusy = false, hasWifi = true)

        assertFalse(wifi.isTrying)
    }
}
