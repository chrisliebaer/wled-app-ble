package ca.cgagnier.wlednativeandroid.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.lifecycleScope
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.SegmentPost
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * One group of the device's effects as a list to choose one from; the current one ([current]) is selected.
 * Choosing one sets the effect of the first segment and goes back to the device's screen.
 */
class EffectPickerScreen(
    carContext: CarContext,
    private val device: Device,
    private val current: Int?,
    private val group: EffectGroup,
    private val names: List<String>,
) : Screen(carContext),
    KoinComponent {
    private val deviceApiFactory: DeviceApiFactory by inject()

    override fun onGetTemplate(): Template {
        val title = carContext.getString(
            R.string.car_effect_group,
            carContext.getString(R.string.car_effect),
            group.label,
        )
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, title))
            .setStartHeaderAction(Action.BACK)
            .build()
        // "Other" closes the list: it is selected when the current effect is in another group.
        // Android Auto limit: a list of choices always has one selected
        val items = ItemList.Builder().setOnSelectedListener {
            if (it < group.ids.size) select(group.ids[it]) else screenManager.pop()
        }
        group.ids.forEach { items.addItem(Row.Builder().setTitle(names[it]).build()) }
        items.addItem(Row.Builder().setTitle(carContext.getString(R.string.car_effect_other)).build())
        items.setSelectedIndex(group.ids.indexOf(current).takeIf { it >= 0 } ?: group.ids.size)
        return ListTemplate.Builder().setHeader(header).setSingleList(items.build()).build()
    }

    private fun select(id: Int) {
        lifecycleScope.launch {
            deviceApiFactory.send(device, JsonPost(segments = listOf(SegmentPost(effect = id))))
            screenManager.popTo(DeviceScreen.MARKER)
        }
    }
}
