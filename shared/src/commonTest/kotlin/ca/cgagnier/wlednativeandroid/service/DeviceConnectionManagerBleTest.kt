package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** How [DeviceConnectionManager] handles devices paired over BLE. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceConnectionManagerBleTest {

    private val store = FakeDeviceStore()
    private val factory = FakeDeviceConnectionFactory()

    private fun TestScope.managing(device: Device): DeviceConnectionManager = createTestManager(store, factory).also {
        store.allDevicesFlow.value = listOf(device)
        advanceUntilIdle()
    }

    private fun stateInfoReporting(ip: String): DeviceStateInfo = DeviceStateInfo.createMock(version = "0.15.0").let {
        it.copy(info = it.info.copy(ipAddress = ip))
    }

    /** A device reached over BLE reports [ip]; returns what was saved as its address, if anything. */
    private fun TestScope.addressSavedAfterBleReports(ip: String, address: String = ""): String? {
        managing(Device(macAddress = MAC, address = address, bleId = BLE_ID))
        val connection = factory.createdConnections.getValue(address)
        connection.link.value = ConnectionLink(transport = DeviceTransport.BLE, bleRssi = -60)
        connection.emitStateInfo(stateInfoReporting(ip))
        advanceUntilIdle()
        return store.updatedAddresses[MAC]
    }

    @Test
    fun theFactoryGetsTheBleId() = runTest {
        managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))

        assertEquals(listOf<String?>(BLE_ID), factory.requestedBleIds)
    }

    @Test
    fun aBleIdChangeRecreatesTheConnection() = runTest {
        managing(Device(macAddress = MAC, address = ADDRESS))
        val oldConnection = factory.createdConnections.getValue(ADDRESS)

        store.allDevicesFlow.value = listOf(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        advanceUntilIdle()

        assertEquals(1, oldConnection.destroyCallCount)
    }

    /** The app goes to the background during a request; returns the connection and manager once it would be paused. */
    private fun TestScope.inBackgroundDuringARequest(): Pair<DeviceConnectionManager, FakeDeviceConnection> {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        val connection = factory.createdConnections.getValue(ADDRESS)
        connection.bleGate = CompletableDeferred()
        backgroundScope.launch { manager.requestOverBle(MAC, "POST /update".encodeToByteArray()) }
        runCurrent()
        manager.onBackground()
        advanceTimeBy(60.seconds)
        return manager to connection
    }

    @Test
    fun inTheBackgroundARequestOverBleCanFinish() = runTest {
        val (manager, _) = inBackgroundDuringARequest()

        assertFalse(manager.isPaused.value)
    }

    @Test
    fun theConnectionsPauseAfterTheRequestHasFinished() = runTest {
        val (manager, connection) = inBackgroundDuringARequest()

        connection.bleGate?.complete(Unit)
        runCurrent()

        assertTrue(manager.isPaused.value)
    }

    @Test
    fun comingBackDuringTheRequestKeepsTheConnections() = runTest {
        val (manager, connection) = inBackgroundDuringARequest()
        manager.onForeground()

        connection.bleGate?.complete(Unit)
        advanceTimeBy(60.seconds)

        assertFalse(manager.isPaused.value)
    }

    @Test
    fun theConnectionLinkIsShownOnTheDevice() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        val link = ConnectionLink(transport = DeviceTransport.BLE, bleRssi = -70)

        factory.createdConnections.getValue(ADDRESS).link.value = link
        advanceUntilIdle()

        assertEquals(link, manager.allDevicesWithState.value.single().link)
    }

    @Test
    fun anIpReportedOverBleIsSavedForADeviceWithoutAddress() = runTest {
        assertEquals("192.168.1.77", addressSavedAfterBleReports("192.168.1.77"))
    }

    @Test
    fun anIpReportedOverBleReplacesAnOldIp() = runTest {
        assertEquals("192.168.1.77", addressSavedAfterBleReports("192.168.1.77", address = "192.168.1.20"))
    }

    @Test
    fun anIpReportedOverBleKeepsAHostName() = runTest {
        assertNull(addressSavedAfterBleReports("192.168.1.77", address = "porch.local"))
    }

    @Test
    fun anEmptyIpReportedOverBleIsNotSaved() = runTest {
        // What the board reports while it isn't connected to Wi-Fi
        assertNull(addressSavedAfterBleReports(""))
    }

    @Test
    fun anIpReportedOverWifiIsNotSaved() = runTest {
        managing(Device(macAddress = MAC, address = "203.0.113.9", bleId = BLE_ID))

        factory.createdConnections.getValue("203.0.113.9").emitStateInfo(stateInfoReporting("192.168.1.77"))
        advanceUntilIdle()

        assertNull(store.updatedAddresses[MAC])
    }

    @Test
    fun requestsOverBleReachTheDevicesConnection() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        val answer = BleMessage(BleProtocol.STATUS_OK, "{}".encodeToByteArray())
        factory.createdConnections.getValue(ADDRESS).bleAnswer = answer

        assertSame(answer, manager.requestOverBle(MAC, "GET /json/eff".encodeToByteArray()))
    }

    @Test
    fun aBoardSeenNearbyReachesTheDevicesConnection() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))

        manager.onBleSeenNearby(BLE_ID)

        assertEquals(1, factory.createdConnections.getValue(ADDRESS).bleSeenNearbyCount)
    }

    @Test
    fun updatesOverBleAreThoseOfTheDevicesConnection() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        val update = BleMessage(BleProtocol.STATUS_OK, ByteArray(0))
        val received = async { manager.bleUpdates(MAC).first() }
        runCurrent()

        factory.createdConnections.getValue(ADDRESS).bleUpdates.emit(update)

        assertSame(update, received.await())
    }

    @Test
    fun updatesOverBleOfAnUnknownDeviceAreEmpty() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))

        assertEquals(emptyList(), manager.bleUpdates("001122334455").toList())
    }

    @Test
    fun requestsOverBleForAnUnknownDeviceGetNoAnswer() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))

        assertNull(manager.requestOverBle("001122334455", "GET /json/eff".encodeToByteArray()))
    }

    private companion object {
        const val MAC = "AABBCCDDEEFF"
        const val ADDRESS = "192.168.1.50"
        const val BLE_ID = "9C:13:9E:BA:75:02"
    }
}
