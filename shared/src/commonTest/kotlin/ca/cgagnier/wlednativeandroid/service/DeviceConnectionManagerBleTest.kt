package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.DeviceStateInfo
import ca.cgagnier.wlednativeandroid.repository.ConnectionPreference
import ca.cgagnier.wlednativeandroid.service.ble.BLE_PAGE_IDLE_TIMEOUT
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import ca.cgagnier.wlednativeandroid.service.ble.BleMessage
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import ca.cgagnier.wlednativeandroid.service.ble.awaitBlePageIdle
import ca.cgagnier.wlednativeandroid.service.ble.isMissingBleDevice
import ca.cgagnier.wlednativeandroid.service.ble.keepBleConnected
import ca.cgagnier.wlednativeandroid.service.ble.keepBleConnectedWhileUsed
import ca.cgagnier.wlednativeandroid.service.ble.onBlePageTouched
import ca.cgagnier.wlednativeandroid.service.websocket.ConnectionLink
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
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
import kotlin.time.Duration.Companion.minutes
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

    /** A device connected over BLE. */
    private fun TestScope.onlineOverBle(): DeviceConnectionManager {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        val connection = factory.createdConnections.getValue(ADDRESS)
        connection.link.value = ConnectionLink(transport = DeviceTransport.BLE, bleRssi = -60)
        connection.emitStateInfo(stateInfoReporting(ADDRESS))
        runCurrent()
        return manager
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
    fun aChangedPreferenceRecreatesTheConnectionOfAPairedDevice() = runTest {
        val preference = MutableStateFlow(ConnectionPreference.PreferWifi)
        val manager = createTestManager(store, factory, connectionPreference = preference)
        store.allDevicesFlow.value = listOf(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        advanceUntilIdle()
        val oldConnection = factory.createdConnections.getValue(ADDRESS)

        preference.value = ConnectionPreference.BluetoothOnly
        advanceUntilIdle()

        assertEquals(1, oldConnection.destroyCallCount)
        assertEquals(
            listOf(ConnectionPreference.PreferWifi, ConnectionPreference.BluetoothOnly),
            factory.requestedPreferences,
        )
        assertEquals(ConnectionPreference.BluetoothOnly, manager.device.connectionPreference)
    }

    @Test
    fun anUnpairedDeviceKeepsWifi() = runTest {
        val preference = MutableStateFlow(ConnectionPreference.PreferWifi)
        val manager = createTestManager(store, factory, connectionPreference = preference)
        store.allDevicesFlow.value = listOf(Device(macAddress = MAC, address = ADDRESS))
        advanceUntilIdle()

        preference.value = ConnectionPreference.BluetoothOnly
        advanceUntilIdle()

        assertEquals(listOf(ConnectionPreference.PreferWifi), factory.requestedPreferences)
        assertEquals(ConnectionPreference.PreferWifi, manager.device.connectionPreference)
    }

    @Test
    fun withBlePreferredABoardIsLookedForWhileItIsConnectedOverWifi() = runTest {
        val preference = MutableStateFlow(ConnectionPreference.PreferBluetooth)
        val manager = createTestManager(store, factory, connectionPreference = preference)
        store.allDevicesFlow.value = listOf(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        advanceUntilIdle()
        val connection = factory.createdConnections.getValue(ADDRESS)
        assertTrue(manager.isMissingBleDevice.first())
        manager.onBleSeenNearby(BLE_ID, BROADCAST)
        assertEquals(1, connection.bleSeenNearbyCount)

        connection.link.value = ConnectionLink(transport = DeviceTransport.BLE)
        runCurrent()

        assertFalse(manager.isMissingBleDevice.first())
        manager.onBleSeenNearby(BLE_ID, BROADCAST)
        assertEquals(1, connection.bleSeenNearbyCount)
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

        manager.onBleSeenNearby(BLE_ID, BROADCAST)

        assertEquals(1, factory.createdConnections.getValue(ADDRESS).bleSeenNearbyCount)
    }

    @Test
    fun aBoardSeenWithoutItsStateIsIgnored() = runTest {
        val manager = managing(Device(macAddress = MAC, address = ADDRESS, bleId = BLE_ID))
        factory.createdConnections.getValue(ADDRESS).pause()

        manager.onBleSeenNearby(BLE_ID, broadcast = null)

        assertEquals(0, factory.createdConnections.getValue(ADDRESS).bleSeenNearbyCount)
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
        runCurrent()
        assertFalse(connection.isBleWanted)
    }

    @Test
    fun aChangedStateConnectsTheDeviceOnlyToSendIt() = runTest {
        val manager = seen(BROADCAST)
        val connection = factory.createdConnections.getValue(ADDRESS)
        connection.sendStateDeferred = CompletableDeferred()

        val sent = async { manager.setPower(MAC, isOn = false) }
        runCurrent()
        assertTrue(connection.isBleWanted)

        connection.sendStateDeferred?.complete(true)
        assertTrue(sent.await())
        assertEquals(false, manager.device.state?.isOn)
        assertFalse(connection.isBleWanted)
    }

    @Test
    fun aBlePageIsIdleAfterTwoMinutesWithoutRequests() = runTest {
        val manager = onlineOverBle()
        val idle = backgroundScope.async { manager.awaitBlePageIdle(MAC) }

        advanceTimeBy(BLE_PAGE_IDLE_TIMEOUT - 1.seconds)
        assertFalse(idle.isCompleted)
        advanceTimeBy(2.seconds)
        assertTrue(idle.isCompleted)
    }

    @Test
    fun aRequestStartsTheIdleTimeAgain() = runTest {
        val manager = onlineOverBle()
        val idle = backgroundScope.async { manager.awaitBlePageIdle(MAC) }

        advanceTimeBy(90.seconds)
        manager.requestOverBle(MAC, "GET /json/si".encodeToByteArray())
        advanceTimeBy(90.seconds)
        assertFalse(idle.isCompleted)
        advanceTimeBy(31.seconds)
        assertTrue(idle.isCompleted)
    }

    @Test
    fun aRunningRequestHoldsTheIdleTime() = runTest {
        val manager = onlineOverBle()
        val connection = factory.createdConnections.getValue(ADDRESS)
        connection.bleGate = CompletableDeferred()
        val idle = backgroundScope.async { manager.awaitBlePageIdle(MAC) }
        backgroundScope.launch { manager.requestOverBle(MAC, "POST /update".encodeToByteArray()) }

        advanceTimeBy(5.minutes)
        assertFalse(idle.isCompleted)
        connection.bleGate?.complete(Unit)
        advanceTimeBy(BLE_PAGE_IDLE_TIMEOUT + 1.seconds)
        assertTrue(idle.isCompleted)
    }

    @Test
    fun anIdlePageReleasesTheBoardUntilTheNextRequest() = runTest {
        val manager = onlineOverBle()
        val connection = factory.createdConnections.getValue(ADDRESS)
        backgroundScope.launch { manager.keepBleConnectedWhileUsed(MAC) }
        runCurrent()
        assertTrue(connection.isBleWanted)

        advanceTimeBy(BLE_PAGE_IDLE_TIMEOUT + 1.seconds)
        assertFalse(connection.isBleWanted)

        manager.requestOverBle(MAC, "GET /json/si".encodeToByteArray())
        runCurrent()
        assertTrue(connection.isBleWanted)
    }

    @Test
    fun aTouchConnectsAnIdlePageAgain() = runTest {
        val manager = onlineOverBle()
        val connection = factory.createdConnections.getValue(ADDRESS)
        backgroundScope.launch { manager.keepBleConnectedWhileUsed(MAC) }
        advanceTimeBy(BLE_PAGE_IDLE_TIMEOUT + 1.seconds)
        assertFalse(connection.isBleWanted)

        manager.onBlePageTouched(MAC)
        runCurrent()

        assertTrue(connection.isBleWanted)
    }

    @Test
    fun aTouchStartsTheIdleTimeAgain() = runTest {
        val manager = onlineOverBle()
        val idle = backgroundScope.async { manager.awaitBlePageIdle(MAC) }

        advanceTimeBy(90.seconds)
        manager.onBlePageTouched(MAC)
        advanceTimeBy(90.seconds)
        assertFalse(idle.isCompleted)
        advanceTimeBy(31.seconds)
        assertTrue(idle.isCompleted)
    }

    @Test
    fun aPageOverWifiIsNeverIdle() = runTest {
        val manager = onlineOverBle()
        factory.createdConnections.getValue(ADDRESS).link.value = ConnectionLink(transport = DeviceTransport.WIFI)
        val idle = backgroundScope.async { manager.awaitBlePageIdle(MAC) }

        advanceTimeBy(5.minutes)
        assertFalse(idle.isCompleted)
    }

    @Test
    fun aChangeThatCouldntBeSentIsTakenBack() = runTest {
        val manager = seen(BROADCAST)
        factory.createdConnections.getValue(ADDRESS).sendStateResult = false

        manager.setPower(MAC, isOn = false)

        assertEquals(true, manager.device.state?.isOn)
    }

    /** A board that broadcasts brightness 10 and whose answers to changes the test gives. */
    private suspend fun TestScope.changing(
        vararg brightness: Int,
    ): Triple<DeviceConnectionManager, FakeDeviceConnection, List<CompletableDeferred<Boolean>>> {
        val manager = seen(BROADCAST.copy(brightness = 10))
        val connection = factory.createdConnections.getValue(ADDRESS)
        connection.link.value = ConnectionLink(transport = DeviceTransport.BLE)
        val answers = brightness.map { value ->
            CompletableDeferred<Boolean>().also { answer ->
                connection.sendStateDeferred = answer
                backgroundScope.launch { manager.setBrightness(MAC, value) }
                runCurrent()
            }
        }
        return Triple(manager, connection, answers)
    }

    private suspend fun TestScope.report(connection: FakeDeviceConnection, brightness: Int) {
        val stateInfo = stateInfoReporting("")
        connection.emitStateInfo(stateInfo.copy(state = stateInfo.state.copy(brightness = brightness)))
        runCurrent()
    }

    private val DeviceConnectionManager.brightness get() = device.state?.brightness

    /** The board sends its state as soon as it's connected, before it gets the change. */
    @Test
    fun theStateSentBeforeTheChangeArrivesIsNotShown() = runTest {
        val (manager, connection, answers) = changing(20)

        connection.connect()
        report(connection, 10)
        assertEquals(20, manager.brightness)
        answers[0].complete(true)
        runCurrent()
        assertEquals(20, manager.brightness)
        report(connection, 20)
        report(connection, 50)

        assertEquals(50, manager.brightness)
    }

    @Test
    fun theStateSentBeforeARefusedChangeIsShown() = runTest {
        val (manager, connection, answers) = changing(20)
        connection.connect()
        report(connection, 11)

        answers[0].complete(false)
        runCurrent()

        assertEquals(11, manager.brightness)
    }

    /** The board's report of a change may arrive after its answer to the next one. */
    @Test
    fun aLateReportOfAnEarlierChangeIsNotShown() = runTest {
        val (manager, connection, answers) = changing(20, 30)
        connection.connect()
        answers.forEach { it.complete(true) }
        runCurrent()

        report(connection, 20)
        assertEquals(30, manager.brightness)
        report(connection, 30)
        report(connection, 20)

        assertEquals(20, manager.brightness)
    }

    @Test
    fun aChangeTheBoardNeverReportsIsForgotten() = runTest {
        val (manager, connection, answers) = changing(20)
        connection.connect()
        answers[0].complete(true)
        runCurrent()
        report(connection, 50)
        assertEquals(20, manager.brightness)

        advanceTimeBy(3_001L)

        assertEquals(50, manager.brightness)
    }

    @Test
    fun anAcceptedChangeStaysWhenTheBoardDoesNotReportIt() = runTest {
        val (manager, connection, answers) = changing(20)
        connection.connect()
        report(connection, 10)
        answers[0].complete(true)

        advanceTimeBy(3_001L)

        assertEquals(20, manager.brightness)
    }

    /** While a connection attempt is repeated, the board broadcasts the old state. */
    @Test
    fun aBroadcastWithoutTheChangeIsNotShown() = runTest {
        val (manager, _, _) = changing(20)

        manager.onBleSeenNearby(BLE_ID, BROADCAST.copy(brightness = 10))
        runCurrent()

        assertEquals(20, manager.brightness)
    }

    @Test
    fun aStateOverWifiIsShownAtOnce() = runTest {
        val (manager, connection, answers) = changing(20)
        connection.connect()
        answers[0].complete(true)
        runCurrent()
        report(connection, 10)

        connection.link.value = ConnectionLink()
        report(connection, 40)
        advanceTimeBy(3_001L)

        assertEquals(40, manager.brightness)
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
        runCurrent()
        connection.pause()
        runCurrent()

        assertTrue(manager.device.isNearby)
        // The board hasn't noticed yet that this phone is gone
        advanceTimeBy(5.seconds)
        manager.onBleSeenNearby(BLE_ID, BROADCAST.copy(isBusy = true))
        assertFalse(manager.device.isInUseElsewhere)
        advanceTimeBy(5.seconds)
        manager.onBleSeenNearby(BLE_ID, BROADCAST.copy(isBusy = true))
        assertTrue(manager.device.isInUseElsewhere)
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
