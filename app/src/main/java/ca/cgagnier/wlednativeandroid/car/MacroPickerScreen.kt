package ca.cgagnier.wlednativeandroid.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.lifecycle.lifecycleScope
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.text.Collator

/**
 * The device's macros (presets with an API command, see [CarPreset.isMacro]) as tiles by name. A tap runs the
 * macro and stays here, so a macro can be run again, for example to toggle power back.
 */
class MacroPickerScreen(carContext: CarContext, private val device: Device) :
    Screen(carContext),
    KoinComponent {
    private val deviceApiFactory: DeviceApiFactory by inject()

    /** Null until read; empty when the device didn't answer. */
    private var macros: List<CarPreset>? = null

    /** Whether the device answered. */
    private var answered = false

    /** The macro being run, shown as loading. */
    private var running: Int? = null

    init {
        lifecycleScope.launch {
            val json = reach(device.address) { deviceApiFactory.create(device).getPresets().body }
            answered = json != null
            val collator = Collator.getInstance()
            macros =
                json?.carPresets().orEmpty().filter {
                    it.isMacro
                }.sortedWith { a, b -> collator.compare(a.name, b.name) }
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, R.string.car_macros))
            .setStartHeaderAction(Action.BACK)
            .build()
        val template = GridTemplate.Builder().setHeader(header)
        val list = macros ?: return template.setLoading(true).build()
        val empty = if (answered) R.string.car_no_macros else R.string.is_offline
        val items = ItemList.Builder().setNoItemsMessage(carContext.getString(empty))
        val picture = carContext.symbolTilePicture(R.drawable.outline_handyman_24)
        list.forEach { macro ->
            val item = GridItem.Builder().setTitle(macro.name)
            if (macro.id == running) {
                item.setLoading(true)
            } else {
                item.setImage(picture, GridItem.IMAGE_TYPE_LARGE).setOnClickListener { run(macro) }
            }
            items.addItem(item.build())
        }
        return template.setSingleList(items.build()).build()
    }

    private fun run(macro: CarPreset) {
        running = macro.id
        invalidate()
        lifecycleScope.launch {
            deviceApiFactory.run(device, macro)
            running = null
            invalidate()
        }
    }
}
