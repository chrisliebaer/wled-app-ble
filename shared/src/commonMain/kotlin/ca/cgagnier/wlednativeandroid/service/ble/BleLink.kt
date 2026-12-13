package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.flow.Flow

/**
 * The GATT operations [WledBleConnection] needs from one board, for one connection attempt (a new link is
 * created for every [WledBleConnection.connect]). [KableBleLink] is the real one; tests use a fake.
 *
 * Observations follow Kable's model: [observe] can be collected before [connect]; notifications are enabled
 * while connecting, [connect] fails if that fails, and `onSubscription` runs once they are enabled.
 */
internal interface BleLink {
    /** True while the link is connected (observations included). */
    val isConnected: Flow<Boolean>

    /** @throws BleNotPairedException when the board refuses encrypted access. */
    suspend fun connect()

    fun observe(characteristicUuid: String, onSubscription: suspend () -> Unit = {}): Flow<ByteArray>

    /** Write with response. @throws BleNotPairedException when the board refuses encrypted access. */
    suspend fun write(characteristicUuid: String, data: ByteArray)

    /**
     * Write without waiting for the board's response, which is much faster for several writes in a row. The link still
     * delivers them in order, but a board that refuses encrypted access ignores them.
     */
    suspend fun writeWithoutResponse(characteristicUuid: String, data: ByteArray)

    /** Longest [writeWithoutResponse] this connection allows. */
    suspend fun maxWriteLength(): Int

    /**
     * Asks for more frequent exchanges with the board: shorter round trips, but more battery use. Does nothing where
     * the phone decides by itself (iOS).
     */
    fun setFast(fast: Boolean)

    suspend fun disconnect()

    /** Reads the signal strength of the connected link, in dBm. */
    suspend fun rssi(): Int

    /** Releases the link; it can't be used afterwards. */
    fun close()
}

/** The board refused encrypted access: this phone has no bond with it (see [BleStatus.NOT_PAIRED]). */
internal class BleNotPairedException(cause: Throwable? = null) : Exception("Not paired with the board", cause)
