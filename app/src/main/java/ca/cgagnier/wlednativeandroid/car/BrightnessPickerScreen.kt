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
import ca.cgagnier.wlednativeandroid.util.brightnessToPercent
import ca.cgagnier.wlednativeandroid.util.percentToBrightness
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** Steps a car can choose from, in percent: 100, 75, 50, 25, 0 (off). */
private const val BRIGHTNESS_STEP = 25
private const val BRIGHTNESS_STEP_COUNT = 4
private val BRIGHTNESS_STEPS = (BRIGHTNESS_STEP_COUNT downTo 0).map { it * BRIGHTNESS_STEP }

/**
 * A few brightness steps to choose one from (Android Auto limit: a list of choices always has one selected, so the
 * closest step stands for any other brightness); the one closest to the current brightness ([current], in percent; 0
 * while off) is selected. Choosing one sets it and goes back; 0 switches the device off.
 */
class BrightnessPickerScreen(carContext: CarContext, private val device: Device, private var current: Int?) :
    Screen(carContext),
    KoinComponent {
    init {
        countAsUse(device)
        followState(device) { state ->
            // 0 while off, as the device's screen opens it
            val percent = if (state.isOn == true) state.brightness?.let { brightnessToPercent(it).roundToInt() } else 0
            if (percent != current) {
                current = percent
                invalidate()
            }
        }
    }

    private val connection: CarConnection by inject()

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, R.string.car_brightness))
            .setStartHeaderAction(Action.BACK)
            .addEndHeaderAction(homeAction())
            .build()
        val items = ItemList.Builder().setOnSelectedListener { select(BRIGHTNESS_STEPS[it]) }
        BRIGHTNESS_STEPS.forEach {
            items.addItem(Row.Builder().setTitle(carContext.getString(R.string.car_text_brightness, it)).build())
        }
        current?.let { percent ->
            items.setSelectedIndex(BRIGHTNESS_STEPS.indices.minBy { abs(BRIGHTNESS_STEPS[it] - percent) })
        }
        return ListTemplate.Builder().setHeader(header).setSingleList(items.build()).build()
    }

    private fun select(percent: Int) {
        lifecycleScope.launch {
            connection.send(device, JsonPost(brightness = percentToBrightness(percent.toFloat())))
            screenManager.pop()
        }
    }
}
