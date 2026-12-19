package ca.cgagnier.wlednativeandroid.car

import android.text.SpannableString
import android.text.Spanned
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.CarIconSpan
import androidx.car.app.model.CarText
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.BleSignalLevel
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.WifiSignalLevel
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import ca.cgagnier.wlednativeandroid.repository.UserPreferencesRepository
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.ble.withBleConnection
import ca.cgagnier.wlednativeandroid.service.websocket.DeviceWithState
import ca.cgagnier.wlednativeandroid.ui.components.showsBleSignal
import ca.cgagnier.wlednativeandroid.ui.components.toIconRes
import ca.cgagnier.wlednativeandroid.ui.theme.getColorFromDeviceState
import ca.cgagnier.wlednativeandroid.util.MAX_BRIGHTNESS
import ca.cgagnier.wlednativeandroid.util.brightnessToPercent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.roundToInt

/** How long the app's devices stay unchanged before the list takes them. */
private const val DEVICES_SETTLE_MS = 2000L

/** How long the loading list shows before changed rows. */
private const val ROWS_LOADING_MS = 1000L

/** How long the list waits for the devices' first states when it opens: a scan round. */
private const val FIRST_STATES_MS = 10_000L

/**
 * A row per device with its power and current effect, preset and palette; a tap opens the device's screen. The header's
 * power button switches all devices: off when any is on, otherwise on.
 *
 * Nothing is connected for the list: the states are those the app has, received over Wi-Fi or broadcast by boards in
 * range ([DeviceWithState.state]). Only the names are read from each device, once, over one connection; a change from
 * here connects, sends it and disconnects.
 */
class DeviceListScreen(carContext: CarContext) :
    Screen(carContext),
    KoinComponent {
    private val deviceRepository: DeviceRepository by inject()
    private val connection: CarConnection by inject()
    private val connectionManager: DeviceConnectionManager by inject()
    private val userPreferencesRepository: UserPreferencesRepository by inject()

    /** Leave out the devices that aren't reachable (a setting); they come back once they are. */
    private var hideOffline = false

    /**
     * The devices that have a row, in order; null while the first states arrive with offline devices hidden.
     * Android Auto limit: the car counts a list whose rows change as a new screen, of which an app may only show a few
     * in a row, so the rows are only chosen again when the list starts, when the user comes back to it, or behind a
     * [LoadingScreen].
     */
    private var rows: List<RowKey>? = null

    /** Whether a device's screen was opened from here, so the next start is a step back to this list. */
    private var openedDevice = false

    /** Null until the list is read. */
    private var devices: List<Device>? = null

    /** Whether the first states had their time to arrive; until then a device without one shows as loading. */
    private var isFirstWaitOver = false

    /** Preset names by id, by MAC address. */
    private val presetNames = mutableMapOf<String, Map<Int, String>>()

    /** Effect names (id = position), by MAC address. */
    private val effectNames = mutableMapOf<String, List<String>>()

    /** The preset each device had when its names were last read, by MAC address: a new one may need them again. */
    private val namesReadFor = mutableMapOf<String, Int?>()

    /** MAC addresses of the devices whose names are being read. */
    private val readingNames = mutableSetOf<String>()

    /** MAC addresses of the devices being switched. */
    private val switching = mutableSetOf<String>()

    init {
        lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    if (devices == null) {
                        refresh()
                    } else {
                        // Back from a device's screen or another app: keep what is known and update it.
                        // Android Auto limit: without the loading list, which the car counts as a new screen (opening
                        // the app from the car's launcher creates a new screen instead)
                        if (openedDevice) rows = chooseRows()
                        openedDevice = false
                        invalidate()
                        lifecycleScope.launch { useDevices(deviceRepository.allDevices.first()) }
                    }
                }
            },
        )
        lifecycleScope.launch {
            userPreferencesRepository.hideOfflineInCar.collect {
                hideOffline = it
                invalidate()
            }
        }
        // Devices added, removed, hidden or renamed in the app while the list is shown
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // Not at every change: a name is saved at every key typed
                deviceRepository.allDevices.debounce(DEVICES_SETTLE_MS).collect { found ->
                    if (devices != null) {
                        useDevices(found)
                        checkRows()
                    }
                }
            }
        }
        // What the rows show, as the app receives it
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                connectionManager.allDevicesWithState
                    .map { devices.orEmpty().map { device -> stateOf(device) to signalIcon(device) } }
                    .distinctUntilChanged()
                    .collect {
                        if (devices == null) return@collect
                        devices.orEmpty().forEach(::readNamesIfNeeded)
                        checkRows()
                        invalidate()
                    }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val list = devices
        val anyOn = list.orEmpty().any { stateOf(it)?.isOn == true }
        val header = Header.Builder()
            .setTitle(carContext.getString(R.string.app_name))
            .setStartHeaderAction(Action.APP_ICON)
        // The buttons are left out while no device is reachable (Android Auto limit: disabled ones look the same in
        // the car)
        if (list.orEmpty().any { stateOf(it) != null }) {
            // End actions are shown in the order added: brightness, then power at the far right
            val full = isFullBrightness()
            header.addEndHeaderAction(
                Action.Builder()
                    .setIcon(carContext.brightnessButtonPicture(full))
                    .setOnClickListener { dimAll(if (full) HALF_BRI else MAX_BRIGHTNESS) }
                    .build(),
            )
            header.addEndHeaderAction(
                Action.Builder()
                    .setIcon(carContext.powerButtonPicture(anyOn))
                    .setOnClickListener { switchAll(on = !anyOn) }
                    .build(),
            )
        }
        val template = ListTemplate.Builder().setHeader(header.build())
        if (list == null) return template.setLoading(true).build()
        val rows = rows ?: return template.setLoading(true).build()
        // By device, with the names the rows were chosen with: a name changed in the app waits for the next rows.
        // Android Auto limit: a changed row title counts as a new screen, see [checkRows]
        val names = rows.associate { it.macAddress to it.name }
        val empty = if (list.isEmpty()) R.string.car_no_devices else R.string.car_no_devices_online
        val items = ItemList.Builder().setNoItemsMessage(carContext.getString(empty))
        list.forEach { device -> names[device.macAddress]?.let { items.addItem(deviceRow(device, it)) } }
        return template.setSingleList(items.build()).build()
    }

    /** The app's live view of [device]. */
    private fun live(device: Device): DeviceWithState? =
        connectionManager.allDevicesWithState.value.firstOrNull { it.device.macAddress == device.macAddress }

    /** The state the row shows: received over Wi-Fi or BLE, or broadcast in range; null when it isn't reachable. */
    private fun stateOf(device: Device): State? = live(device)?.takeIf { it.isOnline || it.isNearby }?.state

    /**
     * Name, how it is reached, power, effect, preset and palette; the power icon has the device's color. A tap opens
     * the device's screen (power is switched there).
     */
    private fun deviceRow(device: Device, name: String): Row {
        val mac = device.macAddress
        val row = Row.Builder().setTitle(title(device, name))
        val state = stateOf(device)
        if ((state == null && !isFirstWaitOver) || mac in switching) {
            // A list can't show a single row as loading; the row says so instead
            return row.addText(carContext.getString(R.string.car_loading)).build()
        }
        if (state == null) {
            return Row.Builder().setTitle(title(device, name, online = false))
                .addText(carContext.getString(R.string.is_offline))
                .setImage(
                    carContext.statusPicture(
                        R.drawable.twotone_signal_wifi_off_24,
                        carContext.getString(R.string.is_offline),
                        OFFLINE_COLOR,
                    ),
                    Row.IMAGE_TYPE_LARGE,
                )
                .build()
        }
        val isOn = state.isOn == true
        // While on, the picture shows the brightness in place of "On"
        val brightness = state.brightness?.takeIf { isOn }
        val label =
            brightness?.let {
                carContext.getString(
                    R.string.car_text_brightness,
                    brightnessToPercent(it).roundToInt(),
                )
            }
                ?: carContext.getString(if (isOn) R.string.control_on else R.string.control_off)
        val color = if (isOn) carReadableColor(getColorFromDeviceState(state)) else OFF_COLOR
        rowLines(device, state).forEach { row.addText(it) }
        return row
            .setImage(
                carContext.statusPicture(R.drawable.outline_power_settings_new_24, label, color),
                Row.IMAGE_TYPE_LARGE,
            )
            .setBrowsable(true)
            .setOnClickListener {
                openedDevice = true
                screenManager.push(DeviceScreen(carContext, device, stateOf(device)))
            }
            .build()
    }

    /**
     * The device's name followed by how it is reached (Wi-Fi or Bluetooth), with its signal strength; only the name
     * when it is [online] = false.
     */
    private fun title(device: Device, name: String, online: Boolean = true): CarText {
        // Android Auto limit: the same text online and offline: the car counts a changed row title (spans aside) as a
        // new screen
        val text = SpannableString("$name  ")
        if (!online) return CarText.create(text)
        text.setSpan(
            CarIconSpan.create(icon(signalIcon(device)), CarIconSpan.ALIGN_CENTER),
            text.length - 1,
            text.length,
            Spanned.SPAN_INCLUSIVE_EXCLUSIVE,
        )
        return CarText.create(text)
    }

    /** As on the phone's device list ([showsBleSignal]); full Wi-Fi bars until the Wi-Fi signal is known. */
    private fun signalIcon(device: Device): Int {
        val live = live(device)
        if (live?.showsBleSignal() == true) return BleSignalLevel.fromRssi(live.bleRssi).toIconRes()
        val rssi = live?.takeIf { it.isOnline }?.stateInfo?.info?.wifi?.rssi
            ?: return R.drawable.twotone_signal_wifi_3_bar_24
        val level = WifiSignalLevel.fromRssi(rssi = rssi, isOnline = true, defaultWhenNull = WifiSignalLevel.NONE)
        return level.toIconRes()
    }

    /**
     * "Effect: … · Palette: …", then "Preset: …" or "Playlist: …" (a running playlist rather than the preset it
     * plays) when one is active. The palette is "None" while the effect draws without one. Names not read yet are left
     * out.
     */
    private fun rowLines(device: Device, state: State): List<String> {
        val segment = state.segment?.firstOrNull()
        val effect = segment?.effect
        val effectData = CarDeviceData.known(device).effectData
        val usesNoPalette = effect != null && effectData != null &&
            !effectUsesPalette(effect, effectData.getOrNull(effect))
        val palette = if (usesNoPalette) {
            carContext.getString(R.string.car_palette_none)
        } else {
            segment?.palette?.let { CarDeviceData.known(device).palettes?.getOrNull(it) }
        }
        val looks = listOfNotNull(
            effectText(device, state)?.let { carContext.getString(R.string.car_text_effect, it) },
            palette?.let { carContext.getString(R.string.car_text_palette, it) },
        ).joinToString(carContext.getString(R.string.car_text_separator))
        val id = state.selectedPlaylistId?.takeIf { it > 0 } ?: state.selectedPresetId?.takeIf { it > 0 }
        val preset = id?.let {
            // The broadcast sends a running playlist as the preset: the saved presets tell playlists apart
            val isPlaylist = it == state.selectedPlaylistId ||
                (CarDeviceData.known(device).presets?.get("$it") as? JsonObject)?.containsKey("playlist") == true
            val name = presetNames[device.macAddress]?.get(it) ?: "$it"
            carContext.getString(if (isPlaylist) R.string.car_text_playlist else R.string.car_text_preset, name)
        }
        return listOfNotNull(looks.takeIf { it.isNotEmpty() }, preset)
    }

    private fun effectText(device: Device, state: State): String? =
        state.segment?.firstOrNull()?.effect?.let { effectNames[device.macAddress]?.getOrNull(it) }

    private fun refresh() {
        lifecycleScope.launch {
            // The setting is known before the first list, so hidden devices don't show for a moment
            hideOffline = userPreferencesRepository.hideOfflineInCar.first()
            devices = carDevices(deviceRepository.allDevices.first())
            presetNames.clear()
            effectNames.clear()
            namesReadFor.clear()
            isFirstWaitOver = false
            // With offline devices hidden, the list loads until every device had its time to be seen.
            // Android Auto limit: rows appearing one by one would each count as a new screen
            rows = if (hideOffline) null else chooseRows()
            invalidate()
            withTimeoutOrNull(FIRST_STATES_MS) {
                connectionManager.allDevicesWithState.first { devices.orEmpty().all { stateOf(it) != null } }
            }
            isFirstWaitOver = true
            rows = chooseRows()
            devices.orEmpty().forEach(::readNamesIfNeeded)
            invalidate()
        }
    }

    /** All devices, or with offline devices hidden only those that are reachable. */
    private fun chooseRows(): List<RowKey> = devices.orEmpty()
        .filter { !hideOffline || stateOf(it) != null }
        .map { RowKey(it.macAddress, carContext.carName(it)) }

    /** The devices the app shows. */
    private fun carDevices(found: List<Device>): List<Device> = found.filterNot { it.isHidden }

    /**
     * Takes the app's devices ([found]) again: what is known about the remaining ones is kept, the names of new ones
     * are read. The rows don't change here, see [checkRows].
     */
    private fun useDevices(found: List<Device>) {
        val list = carDevices(found)
        val macs = list.map { it.macAddress }.toSet()
        listOf(presetNames, effectNames, namesReadFor).forEach { it.keys.retainAll(macs) }
        devices = list
        list.forEach(::readNamesIfNeeded)
        invalidate()
    }

    /**
     * Changed rows (a device that left, came back, is new, removed or renamed) are shown behind a [LoadingScreen],
     * while this list is in front; otherwise they are chosen when the user comes back to it.
     * Android Auto limit: changed rows in a list that is shown would count as a new screen.
     */
    private fun checkRows() {
        if (rows == null || chooseRows() == rows || screenManager.top !== this) return
        // Not in the collecting coroutine, which stops while this list is covered
        lifecycleScope.launch {
            screenManager.push(LoadingScreen(carContext))
            rows = chooseRows()
            delay(ROWS_LOADING_MS)
            if (screenManager.top is LoadingScreen) screenManager.pop()
        }
    }

    /**
     * Reads the preset, effect and palette names and the effects' metadata of a reachable [device] over one
     * connection, when they are missing or its preset is new (a preset made after the names were read).
     */
    private fun readNamesIfNeeded(device: Device) {
        val mac = device.macAddress
        val state = stateOf(device) ?: return
        val preset = state.selectedPresetId?.takeIf { it > 0 }
        val isNewPreset =
            preset != null && presetNames[mac]?.containsKey(preset) == false && namesReadFor[mac] != preset
        val known = CarDeviceData.known(device)
        val isMissing = mac !in presetNames || mac !in effectNames || known.palettes == null || known.effectData == null
        if (mac in readingNames || !(isMissing || isNewPreset)) return
        readingNames += mac
        namesReadFor[mac] = preset
        lifecycleScope.launch {
            try {
                connectionManager.withBleConnection(mac) {
                    CarDeviceData.presets(connection, device)?.let { presetNames[mac] = it.presetNames() }
                    CarDeviceData.effects(connection, device)?.let { effectNames[mac] = it }
                    CarDeviceData.palettes(connection, device)
                    CarDeviceData.effectData(connection, device)
                }
            } finally {
                readingNames -= mac
            }
            invalidate()
        }
    }

    /** Whether every device that is on has full brightness; false when none is on. */
    private fun isFullBrightness(): Boolean {
        val on = devices.orEmpty().mapNotNull { stateOf(it) }.filter { it.isOn == true }
        return on.isNotEmpty() && on.all { (it.brightness ?: 0) >= MAX_BRIGHTNESS }
    }

    /** Sets every device that is on to [brightness]; the others stay off (a brightness would switch them on). */
    private fun dimAll(brightness: Int) {
        devices.orEmpty().filter { stateOf(it)?.isOn == true }
            .forEach { change(it) { connectionManager.setBrightness(it.macAddress, brightness) } }
    }

    /** Switches every reachable device to [on]. */
    private fun switchAll(on: Boolean) {
        devices.orEmpty().filter { stateOf(it) != null }
            .forEach { change(it) { connectionManager.setPower(it.macAddress, on) } }
    }

    /** Sends a change to [device] the way the phone's list does: connected for the change only. */
    private fun change(device: Device, send: suspend () -> Boolean) {
        switching += device.macAddress
        invalidate()
        lifecycleScope.launch {
            try {
                send()
            } finally {
                switching -= device.macAddress
                invalidate()
            }
        }
    }

    private fun icon(drawable: Int, tint: CarColor = CarColor.DEFAULT): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, drawable)).setTint(tint).build()
}

/**
 * Android Auto limit: what a row shows of a device that the car compares when it counts screens: which device, and its
 * title.
 */
private data class RowKey(val macAddress: String, val name: String)
