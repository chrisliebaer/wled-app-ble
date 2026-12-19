package ca.cgagnier.wlednativeandroid.service.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import co.touchlab.kermit.Logger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

private val logger = Logger.withTag("AndroidBluetoothPlatformState")

/**
 * Permission, Bluetooth radio and (Android 11 and earlier) location services, updated from the system's
 * broadcasts. Permissions have no broadcast: they are read again for every collector (a revoked permission
 * restarts the app anyway).
 */
class AndroidBluetoothPlatformState(private val context: Context) : BluetoothPlatformState {

    override fun availability(): Flow<BleAvailability> = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(current())
            }
        }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (needsLocationServices()) filter.addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        // System broadcasts still reach a receiver that isn't exported
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        send(current())
        awaitClose { context.unregisterReceiver(receiver) }
    }

    override fun isBonded(bleId: String): Boolean? = try {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(bleId)
            ?.let { it.bondState == BluetoothDevice.BOND_BONDED }
    } catch (e: SecurityException) {
        logger.w(e) { "Can't read the bond with $bleId" }
        null
    } catch (e: IllegalArgumentException) {
        logger.w(e) { "Can't read the bond with $bleId" }
        null
    }

    private fun current(): BleAvailability {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        return bleAvailabilityOf(
            isSupported = adapter != null &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE),
            hasPermission = { context.hasBluetoothPermissions() },
            isBluetoothOn = { adapter?.isEnabled == true },
            isLocationOn = { !needsLocationServices() || isLocationEnabled() },
        )
    }

    /** Android 12+ scans with `BLUETOOTH_SCAN` (`neverForLocation`); before that, scans need location on. */
    private fun needsLocationServices() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S

    private fun isLocationEnabled(): Boolean {
        val locationManager = context.getSystemService(LocationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }
}
