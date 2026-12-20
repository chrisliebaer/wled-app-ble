package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.BleSignalLevel
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.bleBoardName
import ca.cgagnier.wlednativeandroid.model.resolveDeviceName
import ca.cgagnier.wlednativeandroid.model.wledapi.Info
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import ca.cgagnier.wlednativeandroid.service.DeviceFirstContactService
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.TimeSource
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val logger = Logger.withTag("NearbyBleBoards")

/**
 * A board found in a BLE scan that this phone hasn't paired with yet ("found, not paired").
 * Kept in memory only: it is saved as a [Device] once pairing succeeds.
 *
 * @property isPairing A pairing attempt started from a tap is in progress.
 * @property missedScans Full scans in a row that didn't see the board (reset by any advertisement).
 * @property isInList The board is in the device list already: pairing adds Bluetooth to it.
 */
data class NearbyBleBoard(
    val bleId: String,
    val name: String?,
    val rssi: Int,
    val isPairing: Boolean = false,
    val missedScans: Int = 0,
    val isInList: Boolean = false,
) {
    val signalLevel: BleSignalLevel get() = BleSignalLevel.fromRssi(rssi)
}

/** Sealed class rather than interface: Swift can then mark it Sendable (see AppDatabase.swift). */
sealed class BlePairingResult {
    /** Paired and saved (or an existing device, matched by its Wi-Fi MAC, gained its Bluetooth pairing). */
    data class Paired(val device: Device) : BlePairingResult()

    /** The board refused: it isn't in its pairing window (double-click its button), or the pairing was declined. */
    data object NotPaired : BlePairingResult()

    /** Couldn't connect (out of range, Bluetooth off, BLE unavailable, ...). */
    data object ConnectionFailed : BlePairingResult()

    /** Connected, but the board didn't answer `GET /json/info` with a usable Wi-Fi MAC. */
    data object NoDeviceInfo : BlePairingResult()
}

/** A background scan started by [NearbyBleBoards]; [stop] ends it early (an unfinished round counts no misses). */
class BleScanRound internal constructor(private val job: Job) {
    val isActive: Boolean get() = job.isActive

    fun stop() = job.cancel()

    /** Suspends until the round ends (finished or stopped). */
    suspend fun join() = job.join()
}

/** Where paired boards are stored: the device database, keyed by the Wi-Fi MAC. */
interface PairedBleBoardStore {
    suspend fun isPaired(bleId: String): Boolean

    /** The device in the list with this MAC address, paired or not. */
    suspend fun find(macAddress: String): Device?

    /** Saves the board under `info.mac` with [bleId]; null if [info] has no MAC. */
    suspend fun save(bleId: String, info: Info): Device?
}

/**
 * Boards found by BLE scans that aren't paired yet, and pairing them on request.
 * Paired boards seen by a scan are reported to [onPairedBoardSeen] instead (e.g. to connect them over BLE).
 *
 * A board leaves the list when pairing is attempted (saved on success, discarded on failure) or when two
 * full scans in a row don't see it, and is added again the next time a scan sees it. Nothing here is persisted:
 * the list starts empty with the app.
 */
@Suppress("LongParameterList") // DI constructor requires multiple dependencies
class NearbyBleBoards(
    private val scanner: BleScanner,
    private val connectionFactory: BleConnectionFactory,
    private val store: PairedBleBoardStore,
    private val json: Json,
    private val pairingGate: BlePairingGate,
    private val scope: CoroutineScope,
    private val onPairedBoardSeen: (BleAdvertisement) -> Unit = {},
) {
    private val _boards = MutableStateFlow<Map<String, NearbyBleBoard>>(emptyMap())

    /** Boards this phone is pairing, or was until [OWN_DISCONNECTION_TIME] ago: they report us as a connected phone. */
    private val connectedByPairing = MutableStateFlow<Set<String>>(emptySet())

    /** Keyed by [NearbyBleBoard.bleId]. */
    val boards: StateFlow<Map<String, NearbyBleBoard>> = _boards.asStateFlow()

    /** [boards] for display, sorted by name (unnamed boards last, then by [NearbyBleBoard.bleId]). */
    val sortedBoards: StateFlow<List<NearbyBleBoard>> = _boards
        .map { boards ->
            boards.values.sortedWith(compareBy({ it.name == null }, { it.name?.lowercase() }, { it.bleId }))
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * Scans for [duration] (only while BLE is available, see [GatedBleScanner]), adding boards that aren't
     * paired yet and refreshing the signal of those already listed. Several callers may scan at once.
     * Listens all the time, so that a paired board in use by another phone is noticed soon after the app is opened.
     *
     * When the scan runs its full [duration], each board it didn't see counts a miss, and a board missed by
     * [MISSED_SCANS_BEFORE_REMOVAL] full scans in a row is removed (out of range or switched off): one missed
     * advertisement doesn't make it disappear. A board being paired is kept (it stops advertising once
     * connected). A cancelled scan counts nothing.
     */
    suspend fun scan(duration: Duration = DEFAULT_SCAN_DURATION) {
        val seen = mutableSetOf<String>()
        withTimeoutOrNull(duration) {
            scanner.scan(isFast = true).collect { advertisement ->
                seen += advertisement.bleId
                onAdvertisement(advertisement)
            }
        }
        currentCoroutineContext().ensureActive()
        _boards.update { boards ->
            boards.mapValues { (bleId, board) ->
                if (bleId in seen || board.isPairing) board else board.copy(missedScans = board.missedScans + 1)
            }.filterValues { it.missedScans < MISSED_SCANS_BEFORE_REMOVAL }
        }
    }

    /**
     * Keeps scanning while [isNeeded], for the paired boards only: every advertisement goes to [onPairedBoardSeen]
     * (which ignores boards it doesn't know), and no board is added to or removed from [boards].
     */
    suspend fun watchPairedBoards(isNeeded: Flow<Boolean>) {
        isNeeded.distinctUntilChanged().collectLatest { needed ->
            if (needed) scanner.scan(isFast = false).collect(::reportPairedBoard)
        }
    }

    /** Runs one [scan] round of [DEFAULT_SCAN_DURATION] in the background (alongside a discovery round). */
    fun startScanRound(): BleScanRound = startScanRound(DEFAULT_SCAN_DURATION)

    /** Runs one [scan] round of [duration] in the background. */
    fun startScanRound(duration: Duration): BleScanRound = BleScanRound(scope.launch { scan(duration) })

    /** Runs one [scan] round of [seconds] in the background (Swift-friendly; e.g. the add-device scan button). */
    fun startScanRound(seconds: Int): BleScanRound = startScanRound(seconds.seconds)

    private suspend fun onAdvertisement(advertisement: BleAdvertisement) {
        if (store.isPaired(advertisement.bleId)) {
            reportPairedBoard(advertisement)
            return
        }
        val mac = advertisement.macAddress
        val device = mac?.let { store.find(it) }
        _boards.update { boards ->
            val known = boards[advertisement.bleId]
            val board = known?.copy(rssi = advertisement.rssi, missedScans = 0)
                ?: NearbyBleBoard(advertisement.bleId, advertisement.name, advertisement.rssi)
            val named = when {
                mac != null -> board.copy(name = nameOf(device, advertisement.bleId, mac), isInList = device != null)

                // The MAC address comes in a second packet, which may be missed
                else -> board.copy(name = known?.name ?: advertisement.name)
            }
            boards + (board.bleId to named)
        }
    }

    private fun reportPairedBoard(advertisement: BleAdvertisement) {
        val isOwnConnection = advertisement.bleId in connectedByPairing.value
        onPairedBoardSeen(
            if (isOwnConnection) {
                advertisement.copy(broadcast = advertisement.broadcast?.copy(isBusy = false))
            } else {
                advertisement
            },
        )
    }

    /** The name the board will have once paired. */
    private fun nameOf(device: Device?, bleId: String, mac: String): String =
        resolveDeviceName(device?.copy(bleId = bleId), bleBoardName(mac))

    /**
     * Connects to the board (the phone pairs if it has no bond yet: the board must be in its pairing window),
     * reads its info and saves it. Always disconnects afterwards, and removes the board from [boards].
     */
    suspend fun pair(bleId: String): BlePairingResult {
        _boards.update { boards -> boards[bleId]?.let { boards + (bleId to it.copy(isPairing = true)) } ?: boards }
        connectedByPairing.update { it + bleId }
        val connection = connectionFactory.create(bleId, scope)
        return try {
            pairingGate.pair(bleId) { pairWith(connection) }.also { logger.i { "Pairing $bleId: $it" } }
        } finally {
            withContext(NonCancellable) {
                connection.disconnect()
                _boards.update { it - bleId }
                scope.launch {
                    delay(OWN_DISCONNECTION_TIME)
                    connectedByPairing.update { it - bleId }
                }
            }
        }
    }

    private suspend fun pairWith(connection: BleConnection): BlePairingResult {
        when (connectForPairing(connection)) {
            BleStatus.CONNECTED -> Unit
            BleStatus.NOT_PAIRED -> return BlePairingResult.NotPaired
            BleStatus.CONNECTING, BleStatus.DISCONNECTED -> return BlePairingResult.ConnectionFailed
        }
        val answer = connection.request(INFO_REQUEST)
        val info = answer?.takeIf { it.isOk }?.let { decodeInfo(it.bodyText()) }
            ?: return BlePairingResult.NoDeviceInfo
        val device = store.save(connection.bleId, info) ?: return BlePairingResult.NoDeviceInfo
        return BlePairingResult.Paired(device)
    }

    /**
     * Connects, and tries once more after a connection that failed right away: now and then the board doesn't answer
     * the phone's connection request (seen with the classic ESP32, whose Wi-Fi shares the radio), and a second
     * attempt a moment later connects. A failure after a long wait isn't repeated: the board's pairing window is
     * likely over by then.
     */
    private suspend fun connectForPairing(connection: BleConnection): BleStatus {
        val start = TimeSource.Monotonic.markNow()
        val status = connection.connect()
        if (status != BleStatus.DISCONNECTED || start.elapsedNow() > QUICK_FAILURE) return status
        logger.i { "Connecting to ${connection.bleId} failed right away, trying again" }
        delay(RETRY_DELAY)
        return connection.connect()
    }

    private fun decodeInfo(text: String): Info? = try {
        json.decodeFromString<Info>(text)
    } catch (e: CancellationException) {
        throw e
    } catch (e: SerializationException) {
        logger.w(e) { "Unreadable info from the board" }
        null
    } catch (e: IllegalArgumentException) {
        logger.w(e) { "Unreadable info from the board" }
        null
    }

    companion object {
        /** Same as a discovery round. */
        val DEFAULT_SCAN_DURATION: Duration = 10.seconds

        /** Length of the scan started by the add-device screen's Bluetooth scan button. */
        const val ADD_DEVICE_SCAN_SECONDS = 15

        /** Full scans in a row that must miss a board before it is removed. */
        const val MISSED_SCANS_BEFORE_REMOVAL = 2

        /** A pairing connection that fails within this time is tried once more, see [connectForPairing]. */
        private val QUICK_FAILURE: Duration = 5.seconds

        /** Wait before that second attempt: the board usually answers the next request, as in [WifiOrBleConnection]. */
        private val RETRY_DELAY: Duration = 200.milliseconds

        /** The board may report this phone as connected for some seconds after it disconnected. */
        private val OWN_DISCONNECTION_TIME = 10.seconds
        private const val INFO_REQUEST = "GET /json/info"
    }
}

/** [PairedBleBoardStore] on the device database. */
class DevicePairedBleBoardStore(
    private val repository: DeviceRepository,
    private val firstContact: DeviceFirstContactService,
) : PairedBleBoardStore {
    override suspend fun isPaired(bleId: String): Boolean = repository.findDeviceByBleId(bleId) != null

    override suspend fun find(macAddress: String): Device? = repository.findDeviceByMacAddress(macAddress)

    override suspend fun save(bleId: String, info: Info): Device? = firstContact.upsertPairedBleDevice(bleId, info)
}
