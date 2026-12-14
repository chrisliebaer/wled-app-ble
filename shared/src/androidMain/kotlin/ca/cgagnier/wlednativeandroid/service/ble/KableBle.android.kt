package ca.cgagnier.wlednativeandroid.service.ble

import android.bluetooth.le.ScanSettings
import com.juul.kable.AndroidPeripheral
import com.juul.kable.AndroidPeripheral.Priority
import com.juul.kable.GattStatusException
import com.juul.kable.Peripheral
import com.juul.kable.ScannerBuilder
import com.juul.kable.toIdentifier

internal actual fun createBlePeripheral(bleId: String): Peripheral = Peripheral(bleId.toIdentifier()) {
    // Renegotiated on every connection; without it the link runs at 23 bytes
    mtu = BleProtocol.PREFERRED_MTU
}

/** The default listens for half a second every five seconds. */
internal actual fun ScannerBuilder.setFast() {
    scanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
}

internal actual fun Peripheral.setFast(fast: Boolean) {
    (this as AndroidPeripheral).requestConnectionPriority(if (fast) Priority.High else Priority.Balanced)
}

// android.bluetooth.BluetoothGatt statuses; GATT_AUTH_FAIL is hidden in the SDK
private const val GATT_INSUFFICIENT_AUTHENTICATION = 5
private const val GATT_INSUFFICIENT_ENCRYPTION = 15
private const val GATT_AUTH_FAIL = 0x89

/** Statuses for a link without (valid) encryption: Android pairs on the first, the others mean pairing failed. */
private val authFailureStatuses =
    setOf(GATT_INSUFFICIENT_AUTHENTICATION, GATT_INSUFFICIENT_ENCRYPTION, GATT_AUTH_FAIL)

internal actual fun Throwable.isBleAuthFailure(): Boolean =
    generateSequence(this) { it.cause }.any { it is GattStatusException && it.status in authFailureStatuses }
