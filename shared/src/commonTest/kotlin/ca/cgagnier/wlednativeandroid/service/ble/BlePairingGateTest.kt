package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlePairingGateTest {

    private val bonded = mutableMapOf<String, Boolean?>()
    private val gate = BlePairingGate(isBonded = { bonded[it] })

    @Test
    fun anotherBoardWaitsWhileOneIsPairing() = runTest {
        val pairingDone = CompletableDeferred<Unit>()
        launch { gate.pair(PAIRING) { pairingDone.await() } }
        runCurrent()
        var started = false
        val other = async {
            gate.connect(OTHER) {
                started = true
                BleStatus.CONNECTED
            }
        }
        runCurrent()
        assertFalse(started)

        pairingDone.complete(Unit)
        assertEquals(BleStatus.CONNECTED, other.await())
        assertTrue(started)
    }

    @Test
    fun theBoardsOwnConnectionAlsoWaitsForItsPairing() = runTest {
        val pairingDone = CompletableDeferred<Unit>()
        launch { gate.pair(PAIRING) { pairingDone.await() } }
        runCurrent()
        var started = false
        launch {
            gate.connect(PAIRING) {
                started = true
                BleStatus.CONNECTED
            }
        }
        runCurrent()

        assertFalse(started)
        pairingDone.complete(Unit)
    }

    @Test
    fun aRunningAttemptIsStoppedWhenAnotherBoardPairs() = runTest {
        var cancelled = false
        val other = async {
            gate.connect(OTHER) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        runCurrent()
        launch { gate.pair(PAIRING) { } }

        assertEquals(BleStatus.DISCONNECTED, other.await())
        assertTrue(cancelled)
    }

    @Test
    fun thePairingConnects() = runTest {
        bonded[PAIRING] = false
        val status = gate.pair(PAIRING) { gate.connect(PAIRING) { BleStatus.CONNECTED } }

        assertEquals(BleStatus.CONNECTED, status)
    }

    @Test
    fun aBoardWithoutBondIsNotConnected() = runTest {
        bonded[OTHER] = false
        var started = false
        val status = gate.connect(OTHER) {
            started = true
            BleStatus.CONNECTED
        }

        assertEquals(BleStatus.NOT_PAIRED, status)
        assertFalse(started)
    }

    @Test
    fun anUnknownBondIsTried() = runTest {
        bonded[OTHER] = null

        assertEquals(BleStatus.CONNECTED, gate.connect(OTHER) { BleStatus.CONNECTED })
    }

    @Test
    fun anAttemptEndsAfterTheTimeout() = runTest {
        val status = gate.connect(OTHER) { awaitCancellation() }

        assertEquals(BleStatus.DISCONNECTED, status)
        assertEquals(BlePairingGate.ATTEMPT_TIMEOUT.inWholeMilliseconds, testScheduler.currentTime)
    }

    @Test
    fun thePairingHasMoreTime() = runTest {
        val status = gate.pair(PAIRING) {
            gate.connect(PAIRING) {
                delay(BlePairingGate.ATTEMPT_TIMEOUT * 2)
                BleStatus.CONNECTED
            }
        }

        assertEquals(BleStatus.CONNECTED, status)
    }

    @Test
    fun attemptsRunAsUsualWithoutPairing() = runTest {
        bonded[OTHER] = true

        assertEquals(BleStatus.NOT_PAIRED, gate.connect(OTHER) { BleStatus.NOT_PAIRED })
    }

    private companion object {
        const val PAIRING = "A8:42:E3:BB:CF:A1"
        const val OTHER = "9C:13:9E:BA:75:01"
    }
}
