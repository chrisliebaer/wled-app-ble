package ca.cgagnier.wlednativeandroid.service.ble

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = Logger.withTag("BlePairingGate")

/**
 * Decides which connection attempts may use the radio. The phone pairs with one board at a time, and an attempt to
 * reach another board meanwhile makes the pairing fail.
 *
 * - While a board [pair]s, all other connection attempts wait, and those already running are cancelled.
 * - A board this phone has no bond with ([isBonded] false, e.g. removed in the phone's Bluetooth settings) isn't
 *   connected at all: every attempt would start a pairing that the board refuses outside its pairing window, and that
 *   pairing goes on in the phone's Bluetooth stack for some seconds after the attempt ends. The attempt reports
 *   [BleStatus.NOT_PAIRED] instead, so the device shows that it needs to be paired again.
 * - Attempts other than a pairing end after [attemptTimeout]: a board in range connects in a second or two, and only a
 *   pairing needs longer (the phone may wait for the user to confirm it).
 *
 * @param isBonded See [BluetoothPlatformState.isBonded].
 */
class BlePairingGate(
    private val isBonded: (bleId: String) -> Boolean? = { null },
    private val attemptTimeout: Duration = ATTEMPT_TIMEOUT,
) {
    /** Marks the coroutine that runs a pairing, so its own connection attempt is let through. */
    private class Pairing(val bleId: String) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Pairing>
    }

    private val pairingId = MutableStateFlow<String?>(null)
    private val pairings = Mutex()

    /** Runs [block], the pairing of [bleId], after any other pairing, with all other attempts held back. */
    suspend fun <T> pair(bleId: String, block: suspend () -> T): T = pairings.withLock {
        pairingId.value = bleId
        try {
            withContext(Pairing(bleId)) { block() }
        } finally {
            pairingId.value = null
        }
    }

    /**
     * Runs [attempt], a connection attempt to [bleId]: right away when it belongs to the pairing of [bleId], otherwise
     * once no board is pairing.
     *
     * @return the attempt's result; [BleStatus.NOT_PAIRED] without an attempt when this phone has no bond with the
     *   board; [BleStatus.DISCONNECTED] when it took longer than [attemptTimeout] or was cancelled for a pairing.
     */
    suspend fun connect(bleId: String, attempt: suspend () -> BleStatus): BleStatus {
        if (currentCoroutineContext()[Pairing]?.bleId == bleId) return attempt()
        pairingId.first { it == null }
        if (isBonded(bleId) == false) {
            logger.i { "Not connecting to $bleId: this phone has no bond with it" }
            return BleStatus.NOT_PAIRED
        }
        return coroutineScope {
            val pairing = async { pairingId.first { it != null } }
            val result = async { withTimeoutOrNull(attemptTimeout) { attempt() } ?: timedOut(bleId) }
            select {
                result.onAwait { status ->
                    pairing.cancel()
                    status
                }
                pairing.onAwait { other ->
                    logger.i { "Stopped connecting to $bleId: pairing $other" }
                    result.cancel()
                    BleStatus.DISCONNECTED
                }
            }
        }
    }

    private fun timedOut(bleId: String): BleStatus {
        logger.w { "Connecting to $bleId timed out" }
        return BleStatus.DISCONNECTED
    }

    companion object {
        val ATTEMPT_TIMEOUT: Duration = 10.seconds
    }
}

/** Makes connections whose attempts go through [gate], see [BlePairingGate]. */
class PairingGatedBleConnectionFactory(
    private val factory: BleConnectionFactory,
    private val gate: BlePairingGate,
) : BleConnectionFactory {
    override fun create(bleId: String, scope: CoroutineScope): BleConnection =
        PairingGatedBleConnection(factory.create(bleId, scope), gate)
}

internal class PairingGatedBleConnection(
    private val connection: BleConnection,
    private val gate: BlePairingGate,
) : BleConnection by connection {
    override suspend fun connect(): BleStatus = gate.connect(bleId) { connection.connect() }
}
