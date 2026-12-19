package ca.cgagnier.wlednativeandroid.service.ble

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/** Whether BLE can be used right now, or the first reason it can't. */
enum class BleAvailability {
    READY,

    /** The "Enable Bluetooth (BLE)" setting is off. */
    DISABLED_IN_SETTINGS,

    /** Android: the Bluetooth runtime permissions are missing. iOS: Bluetooth access isn't allowed. */
    NO_PERMISSION,
    BLUETOOTH_OFF,

    /** Android 11 and earlier only: scanning also needs location services on. */
    LOCATION_OFF,

    /** The phone has no Bluetooth Low Energy. */
    NOT_SUPPORTED,
}

/**
 * The phone's side of [BleAvailability]: permission, radio, location services.
 * Never [BleAvailability.DISABLED_IN_SETTINGS].
 */
fun interface BluetoothPlatformState {
    /**
     * Cold flow, evaluated afresh for every collector, then updated while collected.
     * iOS: must not trigger the system Bluetooth prompt (only the Settings switch asks for access).
     */
    fun availability(): Flow<BleAvailability>

    /**
     * Whether this phone has a bond (pairing keys) with the board [bleId]. Null when the platform doesn't tell
     * (iOS) or can't check right now.
     */
    fun isBonded(bleId: String): Boolean? = null
}

/**
 * Combines the "Enable Bluetooth (BLE)" setting with the phone's state. The phone is only checked while the
 * setting is on, so nothing touches Bluetooth for users who never turn it on.
 */
class BluetoothAvailability(settingEnabled: Flow<Boolean>, platform: BluetoothPlatformState) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val availability: Flow<BleAvailability> = settingEnabled
        .distinctUntilChanged()
        .flatMapLatest { enabled ->
            if (enabled) platform.availability() else flowOf(BleAvailability.DISABLED_IN_SETTINGS)
        }
        .distinctUntilChanged()
}

/**
 * The first unmet requirement, in the order the user has to fix them. Later checks only run once the earlier
 * ones pass (e.g. Android won't report the radio state without the permission).
 *
 * @param isLocationOn True where location services aren't needed (Android 12+, iOS).
 */
internal fun bleAvailabilityOf(
    isSupported: Boolean,
    hasPermission: () -> Boolean,
    isBluetoothOn: () -> Boolean,
    isLocationOn: () -> Boolean,
): BleAvailability = when {
    !isSupported -> BleAvailability.NOT_SUPPORTED
    !hasPermission() -> BleAvailability.NO_PERMISSION
    !isBluetoothOn() -> BleAvailability.BLUETOOTH_OFF
    !isLocationOn() -> BleAvailability.LOCATION_OFF
    else -> BleAvailability.READY
}
