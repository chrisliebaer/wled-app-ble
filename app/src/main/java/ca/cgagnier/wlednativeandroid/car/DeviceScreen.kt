package ca.cgagnier.wlednativeandroid.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.ble.keepBleConnectedWhileUsed
import ca.cgagnier.wlednativeandroid.util.brightnessToPercent
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.roundToInt

/**
 * One device: its brightness and power buttons in the header, and a row each for its color, effect, palette and
 * preset with the current value; a row opens its picker. The state is read when the screen starts and after each
 * change, and follows what the device reports meanwhile.
 *
 * The device is kept connected over BLE while this screen or one of its pickers is used. Left unused for
 * [ca.cgagnier.wlednativeandroid.service.ble.BLE_PAGE_IDLE_TIMEOUT], the board is released and the screens stay (the
 * car shouldn't change on its own, e.g. while the driver looks away); they show what it broadcasts meanwhile, and it
 * connects again when a screen opens or a change is sent.
 */
class DeviceScreen(carContext: CarContext, private val device: Device, initialState: State? = null) :
    Screen(carContext),
    KoinComponent {
    private val connection: CarConnection by inject()
    private val connectionManager: DeviceConnectionManager by inject()

    /** Null until the device answered once; the list's last state at first, so the screen opens with it. */
    private var state: State? = initialState

    /** Whether the device has been tried once; it is offline when it has and [state] is still null. */
    private var tried = initialState != null

    private var presets: Map<Int, CarPreset> = emptyMap()
    private var effects: List<String> = emptyList()
    private var palettes: List<String> = emptyList()
    private var paletteStops: Map<Int, JsonElement> = emptyMap()

    /** How presets look; null until the effects' metadata and the palettes are read. */
    private var looks: PresetLooks? = null

    init {
        countAsUse(device)
        // The effect picker goes back here from its second screen.
        // Android Auto limit: going back returns the steps of the screens it closes
        marker = MARKER
        // What the list read meanwhile, so the rows open with their values and pictures
        use(CarDeviceData.known(device))
        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    lifecycleScope.launch {
                        read()
                        readNames()
                    }
                }
            },
        )
        // Until the screen is closed: its pickers cover it meanwhile
        lifecycleScope.launch { connectionManager.keepBleConnectedWhileUsed(device.macAddress) }
        followState(device) { reported ->
            if (reported != state || !tried) {
                state = reported
                tried = true
                invalidate()
            }
        }
    }

    override fun onGetTemplate(): Template {
        val current = state
        val header = Header.Builder().setTitle(carContext.carName(device)).setStartHeaderAction(Action.BACK)
        if (current != null) {
            val on = current.isOn == true
            // End actions are shown in the order added: home, then power at the far right
            header.addEndHeaderAction(homeAction())
            header.addEndHeaderAction(
                Action.Builder()
                    .setIcon(carContext.powerButtonPicture(on))
                    .setOnClickListener { change(JsonPost(isOn = !on)) }
                    .build(),
            )
        }
        val template = ListTemplate.Builder().setHeader(header.build())
        if (!tried) return template.setLoading(true).build()
        val rows = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.is_offline))
        if (current != null) settingRows(current).forEach { rows.addItem(it) }
        return template.setSingleList(rows.build()).build()
    }

    private fun settingRows(current: State): List<Row> {
        val segment = current.segment?.firstOrNull()
        val colors = segment?.colors.segmentColors()
        return listOf(
            brightnessRow(current),
            settingRow(R.string.car_color, null, colors.firstOrNull()?.let { colorTilePicture(it) }) {
                screenManager.push(ColorPickerScreen(carContext, device, colors.firstOrNull()))
            },
            settingRow(
                R.string.car_effect,
                segment?.effect?.let { effects.getOrNull(it) },
                carContext.symbolTilePicture(R.drawable.wled_effects_24),
            ) {
                screenManager.push(EffectGroupsScreen(carContext, device, segment?.effect))
            },
            paletteRow(segment?.effect, segment?.palette, colors),
            presetRow(current, segment?.effect),
            settingRow(R.string.car_macros, null, carContext.symbolTilePicture(R.drawable.outline_handyman_24)) {
                screenManager.push(MacroPickerScreen(carContext, device))
            },
        )
    }

    private fun brightnessRow(current: State): Row {
        val on = current.isOn == true
        val percent = current.brightness?.let { brightnessToPercent(it).roundToInt() }
        // The value is drawn under the symbol, as on the device list ("Off" while off)
        val label = percent?.takeIf { on }?.let { carContext.getString(R.string.car_text_brightness, it) }
            ?: carContext.getString(R.string.control_off)
        return settingRow(
            R.string.car_brightness,
            null,
            carContext.statusPicture(R.drawable.wled_brightness_24, label, POWER_ON_COLOR),
        ) { screenManager.push(BrightnessPickerScreen(carContext, device, if (on) percent else 0)) }
    }

    private fun paletteRow(effect: Int?, paletteId: Int?, colors: List<Int>): Row {
        // Like the web UI: greyed out while the effect draws without a palette (enabled until the metadata is read)
        val used = effect == null || looks?.usesPalette(effect) != false
        if (!used) {
            // WLED's palette icon in the grey of the disabled row
            val picture = carContext.symbolTilePicture(R.drawable.wled_palette_24, POWER_OFF_COLOR)
            val text = carContext.getString(R.string.car_palette_not_used)
            return settingRow(R.string.car_palette, text, picture, open = null)
        }
        // "Default" shows the palette the effect draws with
        val drawn = paletteId?.let { looks?.paletteDrawn(effect, it) ?: it }
        val picture = drawn?.let { paletteStops[it]?.paletteColors(colors, it) }?.let { paletteTilePicture(it) }
        return settingRow(R.string.car_palette, paletteId?.let { palettes.getOrNull(it) }, picture) {
            screenManager.push(PalettePickerScreen(carContext, device, paletteId, colors))
        }
    }

    private fun presetRow(current: State, effect: Int?): Row {
        // A running playlist rather than the preset it is playing
        val presetId = current.selectedPlaylistId?.takeIf { it > 0 } ?: current.selectedPresetId?.takeIf { it > 0 }
        val preset = presetId?.let { presets[it] }
        val name = presetId?.let { preset?.name ?: carContext.getString(R.string.car_preset_number, it) }
            ?: carContext.getString(R.string.car_no_preset)
        // Without a preset: WLED's Presets icon
        val picture = preset?.let { looks?.picture(it, presets) }
            ?: carContext.symbolTilePicture(R.drawable.wled_presets_24).takeIf { preset == null }
        return settingRow(R.string.car_preset_title, name, picture) {
            screenManager.push(PresetPickerScreen(carContext, device, presetId, effect))
        }
    }

    /** A row that opens a picker; without [open] it is greyed out and can't be tapped. */
    private fun settingRow(
        title: Int,
        value: String?,
        picture: androidx.car.app.model.CarIcon? = null,
        open: (() -> Unit)?,
    ) = Row.Builder()
        .setTitle(carContext.getString(title))
        .apply {
            value?.let { addText(it) }
            picture?.let { setImage(it, Row.IMAGE_TYPE_LARGE) }
            if (open != null) setBrowsable(true).setOnClickListener(open) else setEnabled(false)
        }
        .build()

    private fun change(patch: JsonPost) {
        lifecycleScope.launch {
            connection.send(device, patch)?.let { state = it }
            invalidate()
        }
    }

    private suspend fun read() {
        // Without an answer the rows keep the last known values. Android Auto limit: rows that disappear count as a new
        // screen
        val answer = connection.send(device, JsonPost()) ?: state
        if (answer != state || !tried) {
            state = answer
            tried = true
            invalidate()
        }
    }

    private suspend fun readNames() {
        CarDeviceData.presets(connection, device)
        CarDeviceData.prefetch(connection, device)
        use(CarDeviceData.known(device))
        invalidate()
    }

    private fun use(known: CarDeviceData.Known) {
        known.presets?.let { presets = it.carPresets().associateBy { preset -> preset.id } }
        known.effects?.let { effects = it }
        known.palettes?.let { palettes = it }
        known.paletteStops?.let { paletteStops = it }
        if (looks == null && known.effectData != null && known.paletteStops != null) {
            looks = PresetLooks(
                known.effectData,
                known.paletteStops,
                carContext.symbolTilePicture(R.drawable.outline_handyman_24),
            )
        }
    }

    companion object {
        /** Marks a device's screen in the screen stack. */
        const val MARKER = "device"
    }
}
