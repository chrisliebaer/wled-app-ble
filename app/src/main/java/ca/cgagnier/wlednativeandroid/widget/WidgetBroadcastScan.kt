package ca.cgagnier.wlednativeandroid.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.IntentCompat
import ca.cgagnier.wlednativeandroid.service.ShownScreens
import ca.cgagnier.wlednativeandroid.service.ble.BleBroadcast
import ca.cgagnier.wlednativeandroid.service.ble.BleProtocol
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private val logger = Logger.withTag("WidgetBroadcastScan")

/**
 * Lets Android listen for the boards' broadcasts while the app is closed, so a widget shows its board's state as soon
 * as the phone comes into range. Android filters for the WLED service in the Bluetooth chip and wakes
 * [WidgetBroadcastReceiver] with what it heard. Runs while there are widgets, whether the app runs or not: Android
 * keeps it after the app is closed or removed from the recent apps. Android drops it when the phone restarts, the app
 * is updated or Bluetooth is switched off; the widgets' update after a restart or an app update, their regular update
 * and the app's start start it again ([WledWidgetReceiver.onUpdate],
 * [ca.cgagnier.wlednativeandroid.DevicesApplication]).
 */
object WidgetBroadcastScan {
    /** Android collects the broadcasts meanwhile and wakes the app once with all of them, where the chip can. */
    private const val REPORT_DELAY_MS = 10_000L

    /**
     * Starts the scan, or starts it again: Android would add a second one with the same receiver. Android 8 and later
     * only; before, the widgets keep their regular update.
     */
    fun start(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !hasWidgets(context)) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val scanner = adapter.bluetoothLeScanner ?: return // Bluetooth is off
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(BleProtocol.SERVICE_UUID)).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setReportDelay(if (adapter.isOffloadedScanBatchingSupported) REPORT_DELAY_MS else 0)
            .build()
        try {
            scanner.stopScan(pendingIntent(context))
            val error = scanner.startScan(listOf(filter), settings, pendingIntent(context))
            if (error != 0) logger.w { "Background scan not started: error $error" }
        } catch (e: SecurityException) {
            logger.w(e) { "Background scan not allowed" }
        }
    }

    fun stop(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner ?: return
        try {
            scanner.stopScan(pendingIntent(context))
        } catch (e: SecurityException) {
            logger.w(e) { "Background scan not stopped" }
        }
    }

    private fun hasWidgets(context: Context): Boolean = AppWidgetManager.getInstance(context)
        .getAppWidgetIds(ComponentName(context, WledWidgetReceiver::class.java)).isNotEmpty()

    // Mutable: Android adds the scan results to it
    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, WidgetBroadcastReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )
}

/**
 * Shows what [WidgetBroadcastScan] heard on the widgets of those boards. Not while an app screen is shown: the app
 * updates the widgets with what it gets itself then, which may be newer than a broadcast.
 */
class WidgetBroadcastReceiver :
    BroadcastReceiver(),
    KoinComponent {
    private val widgetManager: WledWidgetManager by inject()
    private val shownScreens: ShownScreens by inject()

    override fun onReceive(context: Context, intent: Intent) {
        if (shownScreens.isAnyShown) return
        val results = IntentCompat.getParcelableArrayListExtra(
            intent,
            BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
            ScanResult::class.java,
        ).orEmpty()
        // The latest one of each board: results arrive in the order they were heard
        val broadcasts = results.mapNotNull { result ->
            val data = result.scanRecord?.getManufacturerSpecificData(BleBroadcast.COMPANY_ID)
            val mac = BleBroadcast.parseMacAddress(data) ?: return@mapNotNull null
            BleBroadcast.parse(data, result.rssi)?.let { mac to it }
        }.toMap()
        if (broadcasts.isEmpty()) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                broadcasts.forEach { (mac, broadcast) -> widgetManager.showBroadcast(context, mac, broadcast) }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
