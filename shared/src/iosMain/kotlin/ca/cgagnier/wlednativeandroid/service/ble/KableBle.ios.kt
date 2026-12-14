package ca.cgagnier.wlednativeandroid.service.ble

import com.juul.kable.Peripheral
import com.juul.kable.ScannerBuilder
import com.juul.kable.toIdentifier

/** Core Bluetooth assigns the MTU itself. Throws if it no longer knows the peripheral (a scan finds it again). */
internal actual fun createBlePeripheral(bleId: String): Peripheral = Peripheral(bleId.toIdentifier())

/** Core Bluetooth doesn't let apps choose. */
internal actual fun ScannerBuilder.setFast() = Unit

/** Core Bluetooth doesn't let apps choose. */
internal actual fun Peripheral.setFast(fast: Boolean) = Unit

/**
 * Kable reports Core Bluetooth errors as `IOException(NSError.description)`, e.g.
 * `Error Domain=CBATTErrorDomain Code=15 "Encryption is insufficient."`.
 */
private val authFailurePattern = Regex(
    // ATT 5 insufficient authentication, 15 insufficient encryption; CBError 14 peer removed pairing information
    """Domain=CBATTErrorDomain Code=(5|15)\b|Domain=CBErrorDomain Code=14\b""",
)

internal actual fun Throwable.isBleAuthFailure(): Boolean =
    generateSequence(this) { it.cause }.any { authFailurePattern.containsMatchIn(it.message.orEmpty()) }
