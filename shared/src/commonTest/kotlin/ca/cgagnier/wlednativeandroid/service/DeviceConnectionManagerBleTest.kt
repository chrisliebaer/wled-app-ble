package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.ble.isMissingBleDevice
import ca.cgagnier.wlednativeandroid.service.ble.keepBleConnected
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

    @Test
    fun pausedAtStartNothingConnectsBeforeTheAppIsOpened() = runTest {
        val manager = createTestManager(store, factory, DeviceConnectionManagerConfig(isPausedAtStart = true))
        store.allDevicesFlow.value = listOf(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        advanceUntilIdle()
        val connection = factory.createdConnections.getValue(ADDRESS)
        assertEquals(0, connection.connectCallCount)

        manager.onForeground()

        assertEquals(1, connection.resumeCallCount)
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

        factory.createdConnections.getValue(ADDRESS).pause()

        manager.onBleSeenNearby(BLE_ID)

        assertEquals(1, factory.createdConnections.getValue(ADDRESS).bleSeenNearbyCount)
    }

    /** The device after its board was seen with [broadcast], while it isn't connected. */
    private fun TestScope.seen(broadcast: BleBroadcast, connecting: Boolean = false): DeviceConnectionManager {
        factory.onConnectionCreated = { it.isConnectingOverBle = connecting }
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        factory.createdConnections.getValue(ADDRESS).pause()
        runCurrent()
        manager.onBleSeenNearby(BLE_ID, broadcast)
        runCurrent()
        return manager
    }

    private val DeviceConnectionManager.device get() = allDevicesWithState.value.single()

    @Test
    fun aDeviceInRangeShowsItsBroadcastState() = runTest {
        val device = seen(BROADCAST).device

        assertTrue(device.isNearby)
        assertFalse(device.isInUseElsewhere)
        assertEquals(BROADCAST.state, device.state)
    }

    @Test
    fun aBoardUsedByAnotherPhoneIsNotConnected() = runTest {
        val device = seen(BROADCAST.copy(isBusy = true)).device

        assertTrue(device.isInUseElsewhere)
        assertEquals(1, factory.createdConnections.getValue(ADDRESS).bleSeenBusyCount)
    }

    @Test
    fun theOwnConnectionBeingMadeIsNotAnotherPhone() = runTest {
        assertFalse(seen(BROADCAST.copy(isBusy = true), connecting = true).device.isInUseElsewhere)
    }

    @Test
    fun aBroadcastIsForgottenWhenNoNewOneArrives() = runTest {
        val manager = seen(BROADCAST)

        advanceTimeBy(21.seconds)

        assertNull(manager.device.broadcast)
    }

    @Test
    fun connectingReplacesTheBroadcast() = runTest {
        val manager = seen(BROADCAST)

        factory.createdConnections.getValue(ADDRESS).connect()
        runCurrent()

        assertNull(manager.device.broadcast)
    }

    @Test
    fun bleIsOnlyWantedWhileTheDeviceIsUsed() = runTest {
        val manager = seen(BROADCAST)
        val connection = factory.createdConnections.getValue(ADDRESS)
        assertFalse(connection.isBleWanted)

        val page = backgroundScope.launch { manager.keepBleConnected(MAC) }
        runCurrent()
        assertTrue(connection.isBleWanted)

        page.cancel()
        advanceTimeBy(4.seconds)
        assertTrue(connection.isBleWanted)
        advanceTimeBy(2.seconds)
        assertFalse(connection.isBleWanted)
    }

    @Test
    fun aChangedStateConnectsTheDeviceForAShortTime() = runTest {
        val manager = seen(BROADCAST)
        val connection = factory.createdConnections.getValue(ADDRESS)

        assertTrue(manager.setPower(MAC, isOn = false))

        assertEquals(false, manager.device.state?.isOn)
        assertTrue(connection.isBleWanted)
        advanceTimeBy(6.seconds)
        assertFalse(connection.isBleWanted)
    }

    @Test
    fun aChangeThatCouldntBeSentIsTakenBack() = runTest {
        val manager = seen(BROADCAST)
        factory.createdConnections.getValue(ADDRESS).sendStateResult = false

        manager.setPower(MAC, isOn = false)

        assertEquals(true, manager.device.state?.isOn)
    }

    @Test
    fun whileConnectingTheChangedStateStays() = runTest {
        val manager = seen(BROADCAST, connecting = true)
        manager.setPower(MAC, isOn = false)

        manager.onBleSeenNearby(BLE_ID, BROADCAST)

        assertEquals(false, manager.device.state?.isOn)
    }

    @Test
    fun theLastStateIsShownAfterDisconnecting() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        val connection = factory.createdConnections.getValue(ADDRESS)
        connection.link.value = ConnectionLink(transport = DeviceTransport.BLE, bleRssi = -60)
        connection.emitStateInfo(stateInfoReporting(""))
        val page = backgroundScope.launch { manager.keepBleConnected(MAC) }
        runCurrent()

        page.cancel()
        advanceTimeBy(6.seconds)
        connection.pause()
        runCurrent()

        assertTrue(manager.device.isNearby)
        // The board hasn't noticed yet that this phone is gone
        manager.onBleSeenNearby(BLE_ID, BROADCAST.copy(isBusy = true))
        assertFalse(manager.device.isInUseElsewhere)
    }

    @Test
    fun aDeviceThatIsntConnectedIsWorthScanningFor() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        assertFalse(manager.isMissingBleDevice.first())

        factory.createdConnections.getValue(ADDRESS).pause()
        runCurrent()

        assertTrue(manager.isMissingBleDevice.first())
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
        val BROADCAST =
            BleBroadcast(isOn = true, isBusy = false, brightness = 128, color = listOf(255, 160, 0), rssi = -60)
    }
}
