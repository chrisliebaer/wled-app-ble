package ca.cgagnier.wlednativeandroid.service.ble

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = Logger.withTag("WledBleConnection")

/**
 * [BleConnection] over the WLED BLE usermod protocol ([BleProtocol]), on top of a [BleLink].
 *
 * @param scope Parent of each connection's coroutines (notification readers, link watcher).
 * @param createLink Makes the link for one connection attempt.
 * @param connectTimeout Upper bound for connecting, including a pairing prompt on the phone
 *   (the board keeps its pairing window open while the prompt waits).
 */
internal class WledBleConnection(
    override val bleId: String,
    private val scope: CoroutineScope,
    private val createLink: (bleId: String) -> BleLink,
    private val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
) : BleConnection {

    /** Everything that belongs to one connection; replaced on every [connect]. */
    private class Session(val link: BleLink, val job: Job) {
        val answers = Channel<BleMessage>(Channel.UNLIMITED)

        /** Waits after each request, then sets the connection back to its normal speed. */
        var slowDown: Job? = null

        @Volatile
        var isFast = false
    }

    private val _status = MutableStateFlow(BleStatus.DISCONNECTED)
    override val status: StateFlow<BleStatus> = _status.asStateFlow()

    private val _siMessages = MutableSharedFlow<BleMessage>(extraBufferCapacity = SI_BUFFER)
    override val siMessages: SharedFlow<BleMessage> = _siMessages.asSharedFlow()

    private val connectMutex = Mutex()
    private val requestMutex = Mutex()
    private var session: Session? = null

    override suspend fun connect(): BleStatus = connectMutex.withLock {
        if (_status.value == BleStatus.CONNECTED) return BleStatus.CONNECTED
        _status.value = BleStatus.CONNECTING
        val link = createLinkOrNull() ?: return finish(BleStatus.DISCONNECTED)
        val newSession = Session(link, SupervisorJob(scope.coroutineContext[Job]))
        session = newSession
        val result = try {
            if (open(newSession)) BleStatus.CONNECTED else BleStatus.DISCONNECTED
        } catch (e: CancellationException) {
            close(newSession)
            _status.value = BleStatus.DISCONNECTED
            throw e
        } catch (e: BleNotPairedException) {
            logger.i(e) { "Board $bleId refused encrypted access (not paired)" }
            BleStatus.NOT_PAIRED
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Bluetooth boundary: Kable and the platform stacks throw many unrelated types
            logger.w(e) { "Connecting to $bleId failed" }
            BleStatus.DISCONNECTED
        }
        if (result == BleStatus.CONNECTED) watchLink(newSession) else close(newSession)
        finish(result)
    }

    private fun finish(result: BleStatus): BleStatus {
        _status.value = result
        return result
    }

    private fun createLinkOrNull(): BleLink? = try {
        createLink(bleId)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // iOS throws when Core Bluetooth doesn't know the peripheral any more (a scan finds it again)
        logger.w(e) { "Can't create a link to $bleId" }
        null
    }

    /** Starts the notification readers and connects. False on timeout. */
    private suspend fun open(session: Session): Boolean {
        val sessionScope = CoroutineScope(scope.coroutineContext + session.job)
        val siSubscribed = CompletableDeferred<Unit>()
        val requestSubscribed = CompletableDeferred<Unit>()
        sessionScope.launch {
            readMessages(session, BleProtocol.SI_CHARACTERISTIC_UUID, siSubscribed) {
                _siMessages.emit(it)
            }
        }
        sessionScope.launch {
            readMessages(session, BleProtocol.REQUEST_CHARACTERISTIC_UUID, requestSubscribed) {
                session.answers.send(it)
            }
        }
        val connected = withTimeoutOrNull(connectTimeout) {
            session.link.connect()
            siSubscribed.await()
            requestSubscribed.await()
        } != null
        if (!connected) {
            logger.w { "Connecting to $bleId timed out" }
            return false
        }
        // The board ignores a chunk that belongs to no message, but only a paired phone is allowed to write it.
        // With response: the requests are written without, and wouldn't notice a refusal
        session.link.write(BleProtocol.REQUEST_CHARACTERISTIC_UUID, byteArrayOf(0))
        return true
    }

    private suspend fun readMessages(
        session: Session,
        characteristicUuid: String,
        subscribed: CompletableDeferred<Unit>,
        onMessage: suspend (BleMessage) -> Unit,
    ) {
        val assembler = BleMessageAssembler()
        session.link.observe(characteristicUuid, onSubscription = { subscribed.complete(Unit) })
            .catch { e -> logger.w(e) { "Notifications from $characteristicUuid stopped" } }
            .collect { chunk ->
                when (val result = assembler.accept(chunk)) {
                    is ChunkResult.Complete -> onMessage(result.message)
                    is ChunkResult.Ignored -> logger.d { "Ignored chunk from $characteristicUuid: ${result.reason}" }
                    ChunkResult.Incomplete -> Unit
                }
            }
    }

    /** Marks the connection lost when the link drops. */
    private fun watchLink(session: Session) {
        CoroutineScope(scope.coroutineContext + session.job).launch {
            session.link.isConnected.first { !it }
            logger.i { "Link to $bleId dropped" }
            if (this@WledBleConnection.session === session) _status.value = BleStatus.DISCONNECTED
            close(session)
        }
    }

    override suspend fun rssi(): Int? {
        val current = session?.takeIf { _status.value == BleStatus.CONNECTED } ?: return null
        return try {
            current.link.rssi()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Bluetooth boundary: a failed read only means no fresh value
            logger.d(e) { "Reading the signal of $bleId failed" }
            null
        }
    }

    override suspend fun request(data: ByteArray, timeout: Duration, onProgress: (Int) -> Unit): BleMessage? =
        requestMutex.withLock {
            val current = session?.takeIf { _status.value == BleStatus.CONNECTED } ?: return null
            // Drop an answer that arrived after an earlier request timed out
            while (current.answers.tryReceive().isSuccess) Unit
            current.slowDown?.cancel()
            if (!current.isFast) setFast(current, true)
            try {
                exchange(current, data, timeout, onProgress)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Bluetooth boundary: a failed write is reported to the caller as no answer
                logger.w(e) { "Writing a request to $bleId failed" }
                null
            } finally {
                current.slowDown = CoroutineScope(scope.coroutineContext + current.job).launch {
                    delay(SLOW_DOWN_DELAY)
                    setFast(current, false)
                }
            }
        }

    /** Faster while there are requests: each one takes several round trips. Costs battery, so not all the time. */
    private fun setFast(session: Session, fast: Boolean) {
        session.isFast = fast
        try {
            session.link.setFast(fast)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Bluetooth boundary: only the speed is affected
            logger.w(e) { "Changing the speed of $bleId failed" }
        }
    }

    /**
     * The writes for a request: as it is if it fits in one, otherwise chunks like the board's answers, with the
     * status bytes 0 (see [BleProtocol]). The board handles the request once all of it has arrived.
     */
    private fun requestWrites(data: ByteArray, maxLength: Int): List<ByteArray> {
        if (data.size <= maxLength) return listOf(data)
        val firstPart = maxLength - BleProtocol.FIRST_CHUNK_HEADER_LENGTH
        val length = ByteArray(Int.SIZE_BYTES) { (data.size shr it * Byte.SIZE_BITS).toByte() }
        val first = byteArrayOf(BleProtocol.FLAG_FIRST.toByte(), 0, 0) + length + data.copyOfRange(0, firstPart)
        val starts = firstPart until data.size step maxLength - 1
        return listOf(first) + starts.map { start ->
            val end = minOf(start + maxLength - 1, data.size)
            val flags = if (end == data.size) BleProtocol.FLAG_LAST else 0
            byteArrayOf(flags.toByte()) + data.copyOfRange(start, end)
        }
    }

    /**
     * Writes a request and waits for its answer. Of a firmware update, only the first write goes out at once, the
     * others when the board accepts them ([BleProtocol.STATUS_CONTINUE]), until it has answered.
     */
    private suspend fun exchange(
        session: Session,
        data: ByteArray,
        timeout: Duration,
        onProgress: (Int) -> Unit,
    ): BleMessage? {
        val maxLength = minOf(BleProtocol.MAX_WRITE_LENGTH, session.link.maxWriteLength())
        val writes = ArrayDeque(requestWrites(data, maxLength))
        var accepted = if (isFirmwareUpdate(data)) maxLength else Int.MAX_VALUE
        var written = 0 // Bytes of the request, without those added to its chunks
        while (true) {
            while (writes.isNotEmpty() && written + writes.first().size <= accepted) {
                val next = writes.removeFirst()
                session.link.writeWithoutResponse(BleProtocol.REQUEST_CHARACTERISTIC_UUID, next)
                written += next.size - if (written == 0) BleProtocol.FIRST_CHUNK_HEADER_LENGTH else 1
            }
            val answer = withTimeoutOrNull(timeout) { session.answers.receiveCatching().getOrNull() } ?: return null
            if (answer.status != BleProtocol.STATUS_CONTINUE) return answer
            onProgress((written * PERCENT / data.size).toInt())
            accepted = answer.bodyText().toIntOrNull() ?: return null
        }
    }

    private fun isFirmwareUpdate(data: ByteArray): Boolean =
        data.decodeToString(0, minOf(data.size, UPDATE_REQUEST.length)) == UPDATE_REQUEST

    override suspend fun disconnect() = connectMutex.withLock {
        session?.let { current ->
            session = null
            try {
                current.link.disconnect()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Bluetooth boundary: the link is released below either way
                logger.w(e) { "Disconnecting from $bleId failed" }
            }
            close(current)
        }
        _status.value = BleStatus.DISCONNECTED
    }

    private fun close(session: Session) {
        session.job.cancel()
        session.answers.close()
        session.link.close()
    }

    companion object {
        val DEFAULT_CONNECT_TIMEOUT: Duration = 30.seconds
        private const val SI_BUFFER = 8
        private const val UPDATE_REQUEST = "POST /update"
        private const val PERCENT = 100L

        /**
         * The switch takes a few hundred milliseconds, so not between the requests of a page that is loading. "Peek"
         * asks for a picture at least every second, so the connection stays fast while it is on.
         */
        private val SLOW_DOWN_DELAY = 3.seconds
    }
}
