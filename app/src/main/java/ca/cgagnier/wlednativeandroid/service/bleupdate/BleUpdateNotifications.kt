package ca.cgagnier.wlednativeandroid.service.bleupdate

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.domain.DeepLinkHandler
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.resolveDeviceName
import ca.cgagnier.wlednativeandroid.service.ble.BleUpdateObserver
import ca.cgagnier.wlednativeandroid.service.ble.BleUpdateProgress

/**
 * The notifications of a firmware update over BLE: a silent one with its progress ([BleUpdateService], which also keeps
 * the app running), then one with its result.
 */
class BleUpdateNotifications(private val context: Context) : BleUpdateObserver {

    private val manager = NotificationManagerCompat.from(context)

    /** @param progress Null when the update has ended already. */
    fun progress(progress: BleUpdateProgress?): Notification = builder(progress?.device)
        .setContentTitle(context.getString(R.string.ble_update_running, name(progress?.device)))
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setProgress(PERCENT, progress?.percent ?: 0, false)
        .setOngoing(true)
        .setSilent(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        .build()

    @SuppressLint("MissingPermission") // Without it, nothing is shown
    fun showProgress(progress: BleUpdateProgress) = manager.notify(PROGRESS_ID, progress(progress))

    override fun onStarted() = BleUpdateService.start(context)

    @SuppressLint("MissingPermission") // Without it, nothing is shown
    override fun onFinished(device: Device, isOk: Boolean, answer: String) {
        val title = if (isOk) R.string.ble_update_successful else R.string.ble_update_failed
        val text = when {
            isOk -> null
            answer.isEmpty() -> context.getString(R.string.ble_update_connection_lost)
            else -> answer
        }
        val notification = builder(device)
            .setContentTitle(context.getString(title, name(device)))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setAutoCancel(true)
            .build()
        manager.notify(RESULT_ID, notification)
    }

    private fun name(device: Device?) = resolveDeviceName(device, context.getString(R.string.default_device_name))

    private fun builder(device: Device?): NotificationCompat.Builder {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
            .setName(context.getString(R.string.ble_update_channel))
            .build()
        manager.createNotificationChannel(channel)
        val openDevice = device?.let {
            val intent = DeepLinkHandler.createDeviceIntent(context, it.macAddress)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            PendingIntent.getActivity(context, 0, intent, flags)
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentIntent(openDevice)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
    }

    companion object {
        const val PROGRESS_ID = 4002
        private const val RESULT_ID = 4003
        private const val CHANNEL_ID = "ble_update_channel"
        private const val PERCENT = 100
    }
}
