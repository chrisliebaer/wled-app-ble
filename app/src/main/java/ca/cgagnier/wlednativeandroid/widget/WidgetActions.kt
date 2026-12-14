package ca.cgagnier.wlednativeandroid.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.action.ActionCallback
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** Hands a tap off to [WidgetActionWorker]: the callback itself may not have network access. */
abstract class WidgetAction :
    ActionCallback,
    KoinComponent {
    private val widgetManager: WledWidgetManager by inject()

    protected suspend fun enqueue(context: Context, glanceId: GlanceId, targetIsOn: Boolean?) {
        val request = WidgetActionRequest(GlanceAppWidgetManager(context).getAppWidgetId(glanceId), targetIsOn)
        WidgetActionWorker.enqueue(context, request)
        if (widgetManager.isPairedOverBle(context, glanceId)) {
            WidgetActionWorker.enqueue(context, request.copy(isOverBle = true))
        }
    }
}

class TogglePowerAction : WidgetAction() {

    companion object {
        val keyIsOn = ActionParameters.Key<Boolean>("isOn")
    }

    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        enqueue(context, glanceId, targetIsOn = !(parameters[keyIsOn] ?: false))
}

class RefreshAction : WidgetAction() {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        enqueue(context, glanceId, targetIsOn = null)
}
