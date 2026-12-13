package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription

/** In-memory [BleLink] that behaves like Kable: observations start once connected, then run `onSubscription`. */
internal class FakeBleLink : BleLink {
    val connected = MutableStateFlow(false)
    override val isConnected: Flow<Boolean> = connected

    var connectFailure: Exception? = null
    var connectHangs = false
    var writeFailure: Exception? = null

    /** Called for every successful write, e.g. to answer a request with [notify]. */
    var onWrite: suspend (characteristicUuid: String, text: String) -> Unit = { _, _ -> }

    val writes = mutableListOf<Pair<String, String>>()
    val rawWrites = mutableListOf<ByteArray>()
    var isClosed = false
        private set

    private val notifications = mapOf(
        BleProtocol.SI_CHARACTERISTIC_UUID to MutableSharedFlow<ByteArray>(),
        BleProtocol.REQUEST_CHARACTERISTIC_UUID to MutableSharedFlow<ByteArray>(),
    )

    override suspend fun connect() {
        connectFailure?.let { throw it }
        if (connectHangs) awaitCancellation()
        connected.value = true
    }

    override fun observe(characteristicUuid: String, onSubscription: suspend () -> Unit): Flow<ByteArray> = flow {
        connected.first { it }
        emitAll(notifications.getValue(characteristicUuid).onSubscription { onSubscription() })
    }

    override suspend fun write(characteristicUuid: String, data: ByteArray) {
        writeFailure?.let { throw it }
        val text = data.decodeToString()
        writes += characteristicUuid to text
        rawWrites += data
        onWrite(characteristicUuid, text)
    }

    /** The writes that didn't wait for a response. */
    val writesWithoutResponse = mutableListOf<String>()
    var maxWriteLength = 514

    override suspend fun writeWithoutResponse(characteristicUuid: String, data: ByteArray) {
        writesWithoutResponse += data.decodeToString()
        write(characteristicUuid, data)
    }

    override suspend fun maxWriteLength(): Int = maxWriteLength

    /** The calls of [setFast]. */
    val speeds = mutableListOf<Boolean>()

    override fun setFast(fast: Boolean) {
        speeds += fast
    }

    override suspend fun disconnect() {
        connected.value = false
    }

    var rssi = -62
    var rssiFailure: Exception? = null

    override suspend fun rssi(): Int {
        rssiFailure?.let { throw it }
        return rssi
    }

    override fun close() {
        isClosed = true
    }

    suspend fun notify(characteristicUuid: String, vararg chunks: ByteArray) {
        chunks.forEach { notifications.getValue(characteristicUuid).emit(it) }
    }
}

/** The chunks the board sends for [body]: a FIRST chunk with the header, then [chunkBody]-sized pieces. */
internal fun boardMessage(body: String, status: Int = BleProtocol.STATUS_OK, chunkBody: Int = 244): Array<ByteArray> {
    val bytes = body.encodeToByteArray()
    val pieces = if (bytes.isEmpty()) listOf(bytes) else bytes.toList().chunked(chunkBody).map { it.toByteArray() }
    return pieces.mapIndexed { index, piece ->
        var flags = 0
        if (index == 0) flags = flags or BleProtocol.FLAG_FIRST
        if (index == pieces.lastIndex) flags = flags or BleProtocol.FLAG_LAST
        val header = if (index == 0) {
            byteArrayOf(
                flags.toByte(),
                status.toByte(),
                (status shr 8).toByte(),
                bytes.size.toByte(),
                (bytes.size shr 8).toByte(),
                (bytes.size shr 16).toByte(),
                (bytes.size shr 24).toByte(),
            )
        } else {
            byteArrayOf(flags.toByte())
        }
        header + piece
    }.toTypedArray()
}
