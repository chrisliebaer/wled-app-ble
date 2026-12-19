package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.Info
import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class NearbyBleBoardsTest {

    private val advertisements = MutableSharedFlow<BleAdvertisement>()
    private val startedScans = mutableListOf<Boolean>()
    private val connection = FakeBleConnection(bleId = BLE_ID, answers = mapOf("GET /json/info" to infoMessage()))
    private val savedBoards = mutableMapOf<String, Info>()
    private var pairedIds = setOf<String>()
    private var listed = listOf<Device>()
    private val pairedSeen = mutableListOf<String>()

    private val store = object : PairedBleBoardStore {
        override suspend fun isPaired(bleId: String) = bleId in pairedIds

        override suspend fun find(macAddress: String) = listed.firstOrNull { it.macAddress == macAddress }

        override suspend fun save(bleId: String, info: Info): Device? {
            val mac = info.macAddress ?: return null
            savedBoards[bleId] = info
            return Device(macAddress = mac, address = "", originalName = info.name, bleId = bleId)
        }
    }

    private fun TestScope.nearby() = NearbyBleBoards(
        scanner = { isFast -> advertisements.onStart { startedScans += isFast } },
        connectionFactory = { _, _ -> connection },
        store = store,
        json = defaultJson,
        pairingGate = BlePairingGate(),
        scope = backgroundScope,
        onPairedBoardSeen = { pairedSeen += it.bleId },
    )

    private suspend fun TestScope.scanning(): NearbyBleBoards = nearby().also { boards ->
        backgroundScope.launch { boards.scan(SCAN) }
        runCurrent()
    }

    private suspend fun TestScope.found(
        bleId: String = BLE_ID,
        name: String? = "WLED-BLE",
        rssi: Int = -65,
        mac: String? = null,
    ) {
        advertisements.emit(BleAdvertisement(bleId, name, rssi, macAddress = mac))
        runCurrent()
    }

    @Test
    fun onlyTheShortScansAreFast() = runTest {
        val boards = nearby()

        backgroundScope.launch { boards.watchPairedBoards(flowOf(true)) }
        runCurrent()
        backgroundScope.launch { boards.scan(SCAN) }
        runCurrent()

        assertEquals(listOf(false, true), startedScans)
    }

    @Test
    fun watchingReportsEveryBoardWithoutListingIt() = runTest {
        val boards = nearby()
        backgroundScope.launch { boards.watchPairedBoards(flowOf(true)) }
        runCurrent()

        found()

        assertEquals(listOf(BLE_ID), pairedSeen)
        assertTrue(boards.boards.value.isEmpty())
    }

    @Test
    fun watchingStopsWhenItIsNotNeeded() = runTest {
        val isNeeded = MutableStateFlow(true)
        backgroundScope.launch { nearby().watchPairedBoards(isNeeded) }
        runCurrent()
        isNeeded.value = false
        runCurrent()

        found()

        assertEquals(emptyList(), pairedSeen)
    }

    @Test
    fun foundBoardIsListed() = runTest {
        val boards = scanning()

        found()

        assertEquals(NearbyBleBoard(BLE_ID, "WLED-BLE", -65), boards.boards.value[BLE_ID])
    }

    @Test
    fun aNewBoardIsNamedAfterItsMacAddress() = runTest {
        val boards = scanning()

        found(name = "WLED") // The packet with the MAC address was missed
        assertEquals("WLED", boards.boards.value[BLE_ID]?.name)
        found(name = "WLED", mac = "9c139eba7500")
        found(name = "WLED")

        assertEquals(NearbyBleBoard(BLE_ID, "WLED_BA7500", -65), boards.boards.value[BLE_ID])
    }

    @Test
    fun aBoardInTheListKeepsItsName() = runTest {
        listed = listOf(Device(macAddress = "9c139eba7500", address = "192.168.1.5", originalName = "Dig-Uno-V3"))
        val boards = scanning()

        found(name = "WLED", mac = "9c139eba7500")

        assertEquals(NearbyBleBoard(BLE_ID, "Dig-Uno-V3", -65, isInList = true), boards.boards.value[BLE_ID])
    }

    @Test
    fun aBoardInTheListWithTheDefaultNameIsNamedAfterItsMacAddress() = runTest {
        listed = listOf(Device(macAddress = "9c139eba7500", address = "192.168.1.5", originalName = "WLED"))
        val boards = scanning()

        found(name = "WLED", mac = "9c139eba7500")

        assertEquals("WLED_BA7500", boards.boards.value[BLE_ID]?.name)
    }

    @Test
    fun pairedBoardIsNotListed() = runTest {
        pairedIds = setOf(BLE_ID)
        val boards = scanning()

        found()

        assertTrue(boards.boards.value.isEmpty())
    }

    @Test
    fun pairedBoardSeenIsReported() = runTest {
        pairedIds = setOf(BLE_ID)
        scanning()

        found()

        assertEquals(listOf(BLE_ID), pairedSeen)
    }

    @Test
    fun unpairedBoardSeenIsNotReportedAsPaired() = runTest {
        scanning()

        found()

        assertTrue(pairedSeen.isEmpty())
    }

    @Test
    fun newAdvertisementUpdatesTheSignal() = runTest {
        val boards = scanning()
        found(rssi = -65)

        found(rssi = -80)

        assertEquals(-80, boards.boards.value.getValue(BLE_ID).rssi)
    }

    @Test
    fun advertisementWithoutNameKeepsTheKnownName() = runTest {
        val boards = scanning()
        found(name = "WLED-BLE")

        found(name = null)

        assertEquals("WLED-BLE", boards.boards.value.getValue(BLE_ID).name)
    }

    @Test
    fun boardMissedByOneFullScanStays() = runTest {
        val boards = scanning()
        found()
        advanceTimeBy(SCAN + 1.seconds)

        boards.scan(SCAN)

        assertEquals(1, boards.boards.value[BLE_ID]?.missedScans)
    }

    @Test
    fun boardMissedByTwoFullScansInARowIsRemoved() = runTest {
        val boards = scanning()
        found()
        advanceTimeBy(SCAN + 1.seconds)

        repeat(2) { boards.scan(SCAN) }

        assertNull(boards.boards.value[BLE_ID])
    }

    @Test
    fun advertisementResetsTheMissedScans() = runTest {
        val boards = scanning()
        found()
        advanceTimeBy(SCAN + 1.seconds)
        boards.scan(SCAN)
        backgroundScope.launch { boards.scan(SCAN) }
        runCurrent()

        found()

        assertEquals(0, boards.boards.value[BLE_ID]?.missedScans)
    }

    @Test
    fun boardSeenDuringAFullScanCountsNoMiss() = runTest {
        val boards = scanning()
        found()
        advanceTimeBy(SCAN + 1.seconds)
        val nextScan = launch { boards.scan(SCAN) }
        runCurrent()

        found()
        nextScan.join()

        assertEquals(0, boards.boards.value[BLE_ID]?.missedScans)
    }

    @Test
    fun cancelledScanCountsNoMiss() = runTest {
        val boards = scanning()
        found()
        advanceTimeBy(SCAN + 1.seconds)
        val nextScan = launch { boards.scan(SCAN) }
        runCurrent()

        nextScan.cancel()
        nextScan.join()

        assertEquals(0, boards.boards.value[BLE_ID]?.missedScans)
    }

    @Test
    fun boardBeingPairedIsNotRemovedByAScan() = runTest {
        val connecting = CompletableDeferred<Unit>()
        connection.connectGate = connecting
        val boards = scanning()
        found()
        advanceTimeBy(SCAN + 1.seconds)
        val pairing = launch { boards.pair(BLE_ID) }
        runCurrent()

        repeat(2) { boards.scan(SCAN) } // the connecting board no longer advertises
        val afterScan = boards.boards.value[BLE_ID]
        connecting.complete(Unit)
        pairing.join()

        assertEquals(true, afterScan?.isPairing)
    }

    @Test
    fun scanRoundEndsAfterItsDuration() = runTest {
        val round = nearby().startScanRound(SCAN)

        advanceTimeBy(SCAN + 1.seconds)

        assertFalse(round.isActive)
    }

    @Test
    fun stoppedScanRoundCountsNoMiss() = runTest {
        val boards = scanning()
        found()
        advanceTimeBy(SCAN + 1.seconds)
        val round = boards.startScanRound(SCAN)
        runCurrent()

        round.stop()
        advanceTimeBy(SCAN + 1.seconds)

        assertEquals(0, boards.boards.value[BLE_ID]?.missedScans)
    }

    @Test
    fun scanRoundInSecondsEndsAfterThoseSeconds() = runTest {
        val round = nearby().startScanRound(seconds = 15)
        advanceTimeBy(14.seconds)

        val activeBeforeTheEnd = round.isActive
        advanceTimeBy(2.seconds)

        assertEquals(true to false, activeBeforeTheEnd to round.isActive)
    }

    @Test
    fun joinWaitsForTheRoundToEnd() = runTest {
        val round = nearby().startScanRound(SCAN)

        round.join()

        assertEquals(SCAN.inWholeMilliseconds, testScheduler.currentTime)
    }

    @Test
    fun sortedBoardsAreSortedByNameWithUnnamedLast() = runTest {
        val boards = scanning()
        found(bleId = "C", name = null)
        found(bleId = "B", name = "kitchen")
        found(bleId = "A", name = "Attic")

        assertEquals(listOf("A", "B", "C"), boards.sortedBoards.value.map { it.bleId })
    }

    @Test
    fun pairSavesTheBoardWithItsWifiMac() = runTest {
        val boards = scanning()
        found()

        val result = boards.pair(BLE_ID)

        assertEquals("aabbccddeeff", assertIs<BlePairingResult.Paired>(result).device.macAddress)
    }

    @Test
    fun pairedBoardLeavesTheList() = runTest {
        val boards = scanning()
        found()

        boards.pair(BLE_ID)

        assertNull(boards.boards.value[BLE_ID])
    }

    @Test
    fun pairDisconnectsAfterwards() = runTest {
        val boards = scanning()
        found()

        boards.pair(BLE_ID)

        assertEquals(1, connection.disconnectCalls)
    }

    @Test
    fun theConnectionUsedForPairingIsNotReportedAsAnotherPhone() = runTest {
        val busy = mutableListOf<Boolean?>()
        val boards = NearbyBleBoards(
            scanner = { advertisements },
            connectionFactory = { _, _ -> connection },
            store = store,
            json = defaultJson,
            pairingGate = BlePairingGate(),
            scope = backgroundScope,
            onPairedBoardSeen = { busy += it.broadcast?.isBusy },
        )
        backgroundScope.launch { boards.watchPairedBoards(flowOf(true)) }
        runCurrent()
        val broadcast = BleBroadcast(isOn = true, isBusy = true, brightness = 9, color = listOf(1, 2, 3), rssi = -60)
        val advertisement = BleAdvertisement(BLE_ID, "WLED", -60, broadcast)

        boards.pair(BLE_ID)
        advertisements.emit(advertisement)
        advanceTimeBy(11.seconds)
        advertisements.emit(advertisement)
        runCurrent()

        assertEquals(listOf<Boolean?>(false, true), busy)
    }

    @Test
    fun pairReportsNotPairedWhenTheBoardRefuses() = runTest {
        connection.connectResult = BleStatus.NOT_PAIRED
        val boards = scanning()
        found()

        assertEquals(BlePairingResult.NotPaired, boards.pair(BLE_ID))
    }

    @Test
    fun pairReportsConnectionFailed() = runTest {
        connection.connectResult = BleStatus.DISCONNECTED
        val boards = scanning()
        found()

        assertEquals(BlePairingResult.ConnectionFailed, boards.pair(BLE_ID))
        assertEquals(2, connection.connectCalls)
    }

    @Test
    fun pairTriesOnceMoreAfterAQuickFailure() = runTest {
        connection.connectResults += BleStatus.DISCONNECTED
        val boards = scanning()
        found()

        assertIs<BlePairingResult.Paired>(boards.pair(BLE_ID))
        assertEquals(2, connection.connectCalls)
    }

    @Test
    fun pairDoesNotRetryARefusal() = runTest {
        connection.connectResult = BleStatus.NOT_PAIRED
        val boards = scanning()
        found()

        boards.pair(BLE_ID)
        assertEquals(1, connection.connectCalls)
    }

    @Test
    fun pairReportsNoDeviceInfoWithoutAnAnswer() = runTest {
        connection.answers = emptyMap()
        val boards = scanning()
        found()

        assertEquals(BlePairingResult.NoDeviceInfo, boards.pair(BLE_ID))
    }

    @Test
    fun pairReportsNoDeviceInfoWithoutAMac() = runTest {
        connection.answers = mapOf("GET /json/info" to infoMessage(mac = null))
        val boards = scanning()
        found()

        assertEquals(BlePairingResult.NoDeviceInfo, boards.pair(BLE_ID))
    }

    @Test
    fun failedPairingDiscardsTheBoard() = runTest {
        connection.connectResult = BleStatus.NOT_PAIRED
        val boards = scanning()
        found()

        boards.pair(BLE_ID)

        assertNull(boards.boards.value[BLE_ID])
    }

    @Test
    fun discardedBoardIsListedAgainWhenFoundAgain() = runTest {
        connection.connectResult = BleStatus.NOT_PAIRED
        val boards = scanning()
        found()
        boards.pair(BLE_ID)

        found()

        assertEquals(BLE_ID, boards.boards.value[BLE_ID]?.bleId)
    }

    @Test
    fun boardIsMarkedPairingWhilePairing() = runTest {
        var duringPairing: NearbyBleBoard? = null
        lateinit var boards: NearbyBleBoards
        boards = NearbyBleBoards(
            scanner = { advertisements },
            connectionFactory = { _, _ ->
                duringPairing = boards.boards.value[BLE_ID]
                connection
            },
            store = store,
            json = defaultJson,
            pairingGate = BlePairingGate(),
            scope = backgroundScope,
        )
        backgroundScope.launch { boards.scan(SCAN) }
        runCurrent()
        found()

        boards.pair(BLE_ID)

        assertEquals(true, duringPairing?.isPairing)
    }

    private companion object {
        const val BLE_ID = "9C:13:9E:BA:75:02"
        val SCAN = 10.seconds

        fun infoMessage(mac: String? = "aabbccddeeff"): BleMessage {
            val macField = mac?.let { """"mac": "$it",""" } ?: ""
            val body = """{ $macField "name": "Kitchen", "ver": "0.15.3", "leds": {}, "wifi": {} }"""
            return BleMessage(BleProtocol.STATUS_OK, body.encodeToByteArray())
        }
    }
}
