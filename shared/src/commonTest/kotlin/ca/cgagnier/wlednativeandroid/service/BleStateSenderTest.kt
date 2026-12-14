package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.ble.BleStateSender
import ca.cgagnier.wlednativeandroid.service.ble.BleStatus
import ca.cgagnier.wlednativeandroid.service.ble.FakeBleConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class BleStateSenderTest {

    private val store = FakeDeviceStore()
    private val factory = FakeDeviceConnectionFactory()
    private val ble = FakeBleConnection(
        answers = mapOf(REQUEST to BleMessage(BleProtocol.STATUS_OK, """{"on":false,"bri":7}""".encodeToByteArray())),
    )
    private val pairedDevice =
        Device(macAddress = "AABBCCDDEEFF", address = "192.168.1.50", bleId = "9C:13:9E:BA:75:02")

    private suspend fun TestScope.send(isAppOpen: Boolean = false, device: Device = pairedDevice): State? {
        val config = DeviceConnectionManagerConfig(isPausedAtStart = !isAppOpen)
        val manager = createTestManager(store, factory, config)
        store.allDevicesFlow.value = listOf(device)
        advanceUntilIdle()
        return BleStateSender(manager, { _, _ -> ble }, defaultJson, backgroundScope)
            .send(device, JsonPost(isOn = false))
    }

    /** With BLE preferred, while the app is closed; [isBusy] null: the board isn't heard. */
    private suspend fun TestScope.sendWithBlePreferred(isBusy: Boolean?): State? {
        val manager = createTestManager(store, factory, DeviceConnectionManagerConfig(isPausedAtStart = true))
        val broadcast = isBusy?.let {
            BleBroadcast(isOn = true, it, brightness = 7, color = listOf(1, 2, 3), rssi = -60)
        }
        return BleStateSender(
            manager,
            { _, _ -> ble },
            defaultJson,
            backgroundScope,
            readBroadcast = { broadcast.takeIf { isBusy != null } },
            connectionPreference = { ConnectionPreference.PreferBluetooth },
        ).send(pairedDevice, JsonPost(isOn = false))
    }

    @Test
    fun withBlePreferredOnlyAFreeBoardIsConnected() = runTest {
        assertNull(sendWithBlePreferred(isBusy = true))
        assertNull(sendWithBlePreferred(isBusy = null))
        assertEquals(0, ble.connectCalls)

        assertEquals(State(isOn = false, brightness = 7), sendWithBlePreferred(isBusy = false))
    }

    @Test
    fun whileTheAppIsClosedItConnectsSendsAndDisconnects() = runTest {
        assertEquals(State(isOn = false, brightness = 7), send())

        assertEquals(listOf(REQUEST), ble.requests)
        assertEquals(1, ble.disconnectCalls)
    }

    @Test
    fun aBoardThatCantBeReachedGivesNothing() = runTest {
        ble.connectResult = BleStatus.DISCONNECTED

        assertNull(send())
        assertEquals(1, ble.disconnectCalls)
    }

    @Test
    fun connectingIsGivenUpAfterAWhile() = runTest {
        ble.connectGate = CompletableDeferred()

        assertNull(send())
        assertEquals(10_000L, currentTime)
        assertEquals(1, ble.disconnectCalls)
    }

    @Test
    fun whileTheAppIsOpenItsConnectionIsUsed() = runTest {
        send(isAppOpen = true)

        assertEquals(listOf(State(isOn = false)), factory.createdConnections.getValue(pairedDevice.address).sentStates)
        assertEquals(0, ble.connectCalls)
    }

    @Test
    fun aDeviceNotPairedOverBleIsNotConnected() = runTest {
        assertNull(send(device = pairedDevice.copy(bleId = null)))
        assertEquals(0, ble.connectCalls)
    }

    private companion object {
        const val REQUEST = "POST /json/state\n{\"on\":false,\"v\":true}"
    }
}
