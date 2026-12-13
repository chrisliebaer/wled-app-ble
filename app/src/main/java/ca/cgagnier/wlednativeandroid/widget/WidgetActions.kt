package ca.cgagnier.wlednativeandroid.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.action.ActionCallback
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

// Both actions hand off to WidgetActionWorker: the callback itself may not have network access.
class TogglePowerAction : ActionCallback {

    companion object {
        val keyIsOn = ActionParameters.Key<Boolean>("isOn")
    }

    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val currentIsOn = parameters[keyIsOn] ?: false
        val appWidgetId = GlanceAppWidgetManager(context).getAppWidgetId(glanceId)

        WidgetActionWorker.enqueue(context, WidgetActionRequest(appWidgetId, targetIsOn = !currentIsOn))
    }
}

class RefreshAction :
    ActionCallback,
    KoinComponent {
    private val widgetManager: WledWidgetManager by inject()

    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val appWidgetId = GlanceAppWidgetManager(context).getAppWidgetId(glanceId)

        val request = WidgetActionRequest(appWidgetId, targetIsOn = null)
        WidgetActionWorker.enqueue(context, request)
        if (widgetManager.isPairedOverBle(context, glanceId)) {
            WidgetActionWorker.enqueue(context, request.copy(isBroadcastOnly = true))
        }
    }
}
