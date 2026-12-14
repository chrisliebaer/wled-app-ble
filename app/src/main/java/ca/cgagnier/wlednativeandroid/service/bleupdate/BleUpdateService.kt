package ca.cgagnier.wlednativeandroid.service.bleupdate

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import ca.cgagnier.wlednativeandroid.service.ble.BleFirmwareUpdate
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import kotlin.time.Duration.Companion.minutes

private val logger = Logger.withTag("BleUpdateService")

/**
 * Keeps the app running in the background, and the phone awake, during a [BleFirmwareUpdate], and shows its progress.
 * The update itself doesn't run here, so it also goes on without this service while the app is open.
 */
class BleUpdateService : Service() {

    private val update: BleFirmwareUpdate by inject()
    private val notifications: BleUpdateNotifications by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var progressJob: Job? = null
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wled:ble-update")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else {
            0
        }
        val notification = notifications.progress(update.progress.value)
        runCatching { ServiceCompat.startForeground(this, BleUpdateNotifications.PROGRESS_ID, notification, type) }
            .onFailure { logger.w(it) { "The update may stop in the background" } }
        wakeLock.acquire(MAX_DURATION.inWholeMilliseconds)
        progressJob?.cancel()
        progressJob = scope.launch {
            update.progress.collect { if (it == null) stopSelf() else notifications.showProgress(it) }
        }
        return START_NOT_STICKY
    }

    /** After about 3 minutes, Android requires the service to stop. */
    override fun onTimeout(startId: Int) = stopSelf()

    override fun onDestroy() {
        scope.cancel()
        wakeLock.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private val MAX_DURATION = 3.minutes

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, BleUpdateService::class.java))
            }.onFailure { logger.w(it) { "The update may stop in the background" } }
        }
    }
}
