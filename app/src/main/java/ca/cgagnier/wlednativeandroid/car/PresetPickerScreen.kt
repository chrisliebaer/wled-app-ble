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
import ca.cgagnier.wlednativeandroid.model.wledapi.NightlightPost
import ca.cgagnier.wlednativeandroid.model.wledapi.SegmentPost
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * The device's presets (macros aside, see [MacroPickerScreen]) as a list to choose one from, each with a tile of how
 * it looks; the current one ([current]) is selected. Sorted by number: users choose the numbers, so they set the
 * order. Choosing one applies it and goes back.
 */
class PresetPickerScreen(
    carContext: CarContext,
    private val device: Device,
    private var current: Int?,
    private var currentEffect: Int?,
) : Screen(carContext),
    KoinComponent {
    private val connection: CarConnection by inject()

    /** Null until read; empty when the device didn't answer. */
    private var presets: List<CarPreset>? = null

    /** Whether the device answered. */
    private var answered = false

    /** How the presets look; null until the effects and palettes are read. */
    private var looks: PresetLooks? = null

    init {
        countAsUse(device)
        followState(device) { state ->
            // A running playlist rather than the preset it is playing, as on the device's screen
            val preset = state.selectedPlaylistId?.takeIf { it > 0 } ?: state.selectedPresetId?.takeIf { it > 0 }
            val effect = state.segment?.firstOrNull()?.effect
            if (preset != current || effect != currentEffect) {
                current = preset
                currentEffect = effect
                invalidate()
            }
        }
        lifecycleScope.launch {
            val json = connection.call(device) { getPresets().body }
            answered = json != null
            presets = json?.carPresets().orEmpty().filterNot { it.isMacro }
            invalidate()
            if (json == null) return@launch
            val effectData = CarDeviceData.effectData(connection, device) ?: return@launch
            val stops = CarDeviceData.paletteStops(connection, device) ?: return@launch
            looks = PresetLooks(effectData, stops, carContext.symbolTilePicture(R.drawable.outline_handyman_24))
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, R.string.car_preset_title))
            .setStartHeaderAction(Action.BACK)
            .addEndHeaderAction(homeAction())
            .build()
        val template = ListTemplate.Builder().setHeader(header)
        val list = presets ?: return template.setLoading(true).build()
        val items = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.is_offline))
        if (answered) {
            // "None" first, then the presets
            items.setOnSelectedListener { if (it == 0) clear() else select(list[it - 1].id) }
            items.addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_preset_none))
                    .setImage(carContext.symbolTilePicture(R.drawable.wled_presets_24), Row.IMAGE_TYPE_LARGE)
                    .build(),
            )
            val byId = list.associateBy { it.id }
            list.forEach { items.addItem(row(it, byId)) }
            items.setSelectedIndex(list.indexOfFirst { it.id == current } + 1)
        }
        return template.setSingleList(items.build()).build()
    }

    private fun row(preset: CarPreset, byId: Map<Int, CarPreset>) = Row.Builder()
        .setTitle(carContext.getString(R.string.car_preset_item, preset.id, preset.name))
        .apply { looks?.picture(preset, byId)?.let { setImage(it, Row.IMAGE_TYPE_LARGE) } }
        .build()

    /**
     * Leaves the preset and stops a playlist, without changing the light. WLED has no request for it; tested on the
     * board: switching the nightlight off clears the preset (stateUpdated() in led.cpp) and setting the effect, even
     * the one shown, stops a playlist (deserializeSegment() in json.cpp). A running nightlight stops too.
     */
    private fun clear() {
        lifecycleScope.launch {
            val effect = currentEffect?.let { listOf(SegmentPost(effect = it)) }
            connection.send(device, JsonPost(nightlight = NightlightPost(isOn = false), segments = effect))
            screenManager.pop()
        }
    }

    private fun select(id: Int) {
        lifecycleScope.launch {
            connection.send(device, JsonPost(presetId = id))
            screenManager.pop()
        }
    }
}
