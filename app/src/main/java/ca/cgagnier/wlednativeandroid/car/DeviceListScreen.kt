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
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import ca.cgagnier.wlednativeandroid.repository.UserPreferencesRepository
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.ui.components.showsBleSignal
import ca.cgagnier.wlednativeandroid.ui.components.toIconRes
import ca.cgagnier.wlednativeandroid.ui.theme.getColorFromDeviceState
import ca.cgagnier.wlednativeandroid.util.MAX_BRIGHTNESS
import ca.cgagnier.wlednativeandroid.util.brightnessToPercent
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.roundToInt

/** How long the app's devices stay unchanged before the list takes them. */
private const val DEVICES_SETTLE_MS = 2000L

/** How long the loading list shows before changed rows. */
private const val ROWS_LOADING_MS = 1000L

/**
 * A row per device with its power and current preset; a tap opens the device's screen. The header's power button
 * switches all devices: off when any is on, otherwise on. The states are read when the screen starts, every
 * [POLL_INTERVAL_MS] while it is shown, and after each change.
 */
class DeviceListScreen(carContext: CarContext) :
    Screen(carContext),
    KoinComponent {
    private val deviceRepository: DeviceRepository by inject()
    private val connection: CarConnection by inject()
    private val connectionManager: DeviceConnectionManager by inject()
    private val userPreferencesRepository: UserPreferencesRepository by inject()

    /** Leave out the devices that didn't answer (a setting); they come back once they answer again. */
    private var hideOffline = false

    /**
     * The devices that have a row, in order; null while the first states are read with offline devices hidden.
     * Android Auto limit: the car counts a list whose rows change as a new screen, of which an app may only show a few
     * in a row, so the rows are only chosen again when the list starts, when the user comes back to it, or behind a
     * [LoadingScreen].
     */
    private var rows: List<RowKey>? = null

    /** Whether a device's screen was opened from here, so the next start is a step back to this list. */
    private var openedDevice = false

    /** Null until the list is read. */
    private var devices: List<Device>? = null

    /** By MAC address. No entry while it is read; null when the device didn't answer. */
    private val states = mutableMapOf<String, State?>()

    /** Preset names by id, by MAC address. */
    private val presetNames = mutableMapOf<String, Map<Int, String>>()

    /** Wi-Fi signal of the devices that answered, by MAC address. */
    private val signals = mutableMapOf<String, WifiSignalLevel>()

    /** Effect names (id = position), by MAC address. */
    private val effectNames = mutableMapOf<String, List<String>>()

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
                        lifecycleScope.launch {
                            useDevices(deviceRepository.allDevices.first())
                            poll()
                        }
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
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(POLL_INTERVAL_MS)
                    poll()
                }
            }
        }
    }

    override fun onGetTemplate(): Template {
        val list = devices
        val anyOn = list.orEmpty().any { states[it.macAddress]?.isOn == true }
        val header = Header.Builder()
            .setTitle(carContext.getString(R.string.app_name))
            .setStartHeaderAction(Action.APP_ICON)
        // The buttons are left out while no device answers (Android Auto limit: disabled ones look the same in the car)
        if (list.orEmpty().any { states[it.macAddress] != null }) {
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

    /**
     * Name, how it is reached, power and current preset; the power icon has the device's color. A tap opens the
     * device's screen (power is switched there); an offline device is read again.
     */
    private fun deviceRow(device: Device, name: String): Row {
        val mac = device.macAddress
        val row = Row.Builder().setTitle(title(device, name))
        if (!states.containsKey(mac) || mac in switching) {
            // A list can't show a single row as loading; the row says so instead
            return row.addText(carContext.getString(R.string.car_loading)).build()
        }
        val state = states[mac] ?: return Row.Builder().setTitle(title(device, name, online = false))
            .addText(carContext.getString(R.string.retry_connection))
            .setImage(
                carContext.statusPicture(
                    R.drawable.twotone_signal_wifi_off_24,
                    carContext.getString(R.string.is_offline),
                    OFFLINE_COLOR,
                ),
                Row.IMAGE_TYPE_LARGE,
            )
            .setOnClickListener { read(device) }
            .build()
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
        return row
            .addText(rowText(device, state))
            .setImage(
                carContext.statusPicture(R.drawable.outline_power_settings_new_24, label, color),
                Row.IMAGE_TYPE_LARGE,
            )
            .setBrowsable(true)
            .setOnClickListener {
                openedDevice = true
                screenManager.push(DeviceScreen(carContext, device, states[device.macAddress]))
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
        val live = connectionManager.allDevicesWithState.value
            .firstOrNull { it.device.macAddress == device.macAddress }
        if (live?.showsBleSignal() == true) return BleSignalLevel.fromRssi(live.bleRssi).toIconRes()
        return signals[device.macAddress]?.toIconRes() ?: R.drawable.twotone_signal_wifi_3_bar_24
    }

    /**
     * "Preset: … · Effect: … · Palette: …": the active preset (a running playlist rather than the preset it plays,
     * "None" without one), the effect and the palette. Names not read yet are left out.
     */
    private fun rowText(device: Device, state: State): String {
        val id = state.selectedPlaylistId?.takeIf { it > 0 } ?: state.selectedPresetId?.takeIf { it > 0 }
        val preset = id?.let { presetNames[device.macAddress]?.get(it) ?: "$it" }
            ?: carContext.getString(R.string.car_preset_none)
        val palette = state.segment?.firstOrNull()?.palette
            ?.let { CarDeviceData.known(device).palettes?.getOrNull(it) }
        return listOfNotNull(
            carContext.getString(R.string.car_text_preset, preset),
            effectText(device, state)?.let { carContext.getString(R.string.car_text_effect, it) },
            palette?.let { carContext.getString(R.string.car_text_palette, it) },
        ).joinToString(carContext.getString(R.string.car_text_separator))
    }

    private fun effectText(device: Device, state: State): String? =
        state.segment?.firstOrNull()?.effect?.let { effectNames[device.macAddress]?.getOrNull(it) }

    private fun refresh() {
        lifecycleScope.launch {
            // The setting is known before the first list, so hidden devices don't show for a moment
            hideOffline = userPreferencesRepository.hideOfflineInCar.first()
            devices = carDevices(deviceRepository.allDevices.first())
            states.clear()
            presetNames.clear()
            effectNames.clear()
            // With offline devices hidden, the list loads until every device has been tried once.
            // Android Auto limit: rows appearing one by one would each count as a new screen
            rows = if (hideOffline) null else chooseRows()
            invalidate()
            coroutineScope {
                devices.orEmpty().forEach { device ->
                    // One request at a time per device: boards drop connections when asked too much at once
                    launch {
                        readState(device)
                        readSignal(device)
                        readNames(device)
                    }
                }
            }
            rows = chooseRows()
            invalidate()
        }
    }

    /** All devices, or with offline devices hidden only those that answered (a null state means no answer). */
    private fun chooseRows(): List<RowKey> = devices.orEmpty()
        .filter { !hideOffline || states[it.macAddress] != null }
        .map { RowKey(it.macAddress, carContext.carName(it)) }

    /** The devices the app shows. */
    private fun carDevices(found: List<Device>): List<Device> = found.filterNot { it.isHidden }

    /**
     * Takes the app's devices ([found]) again: what is known about the remaining ones is kept, devices that are new
     * are read. The rows don't change here, see [checkRows].
     */
    private fun useDevices(found: List<Device>) {
        val list = carDevices(found)
        val known = devices.orEmpty().map { it.macAddress }.toSet()
        val macs = list.map { it.macAddress }.toSet()
        listOf(states, presetNames, effectNames, signals).forEach { it.keys.retainAll(macs) }
        devices = list
        list.filter { it.macAddress !in known }.forEach { device ->
            lifecycleScope.launch {
                readState(device)
                checkRows()
                readSignal(device)
                readNames(device)
            }
        }
        invalidate()
    }

    /**
     * Changed rows (a device that left, came back, is new, removed or renamed) are shown behind a [LoadingScreen],
     * while this list is in front; otherwise they are chosen when the user comes back to it.
     * Android Auto limit: changed rows in a list that is shown would count as a new screen.
     */
    private fun checkRows() {
        if (rows == null || chooseRows() == rows || screenManager.top !== this) return
        // Not in the polling coroutine, which stops while this list is covered
        lifecycleScope.launch {
            screenManager.push(LoadingScreen(carContext))
            rows = chooseRows()
            delay(ROWS_LOADING_MS)
            if (screenManager.top is LoadingScreen) screenManager.pop()
        }
    }

    /**
     * Reads every device's state again without showing it as loading, and the preset and effect names it is still
     * missing; devices being switched are skipped.
     */
    private suspend fun poll() {
        pollStates()
        checkRows()
    }

    private suspend fun pollStates() = coroutineScope {
        devices.orEmpty().filterNot { it.macAddress in switching }.forEach { device ->
            launch {
                val state = connection.send(device, JsonPost())
                if (device.macAddress !in switching && states[device.macAddress] != state) {
                    states[device.macAddress] = state
                    invalidate()
                }
                if (state != null) {
                    // A preset made after the names were read: read them again
                    val preset = state.selectedPresetId?.takeIf { it > 0 }
                    if (preset != null && presetNames[device.macAddress]?.containsKey(preset) == false) {
                        presetNames.remove(device.macAddress)
                    }
                    readSignal(device)
                    readNames(device)
                }
            }
        }
    }

    /** Shows [device] as loading and reads its state. */
    private fun read(device: Device) {
        lifecycleScope.launch { readState(device) }
    }

    private suspend fun readState(device: Device) {
        states.remove(device.macAddress)
        invalidate()
        states[device.macAddress] = connection.send(device, JsonPost())
        invalidate()
    }

    /** Reads the Wi-Fi signal of [device]; the row's icon follows it the same way as in the app's list. */
    private suspend fun readSignal(device: Device) {
        val rssi = connection.call(device) { getInfo().body }?.wifi?.rssi ?: return
        val level = WifiSignalLevel.fromRssi(rssi = rssi, isOnline = true, defaultWhenNull = WifiSignalLevel.NONE)
        if (signals.put(device.macAddress, level) != level) invalidate()
    }

    /** Reads the preset and effect names of [device] that aren't known yet. */
    private suspend fun readNames(device: Device) {
        val mac = device.macAddress
        if (mac !in presetNames) {
            CarDeviceData.presets(connection, device)?.let {
                presetNames[mac] = it.presetNames()
                invalidate()
            }
        }
        if (mac !in effectNames) {
            CarDeviceData.effects(connection, device)?.let {
                effectNames[mac] = it
                invalidate()
            }
        }
        // The rest the device's screen shows, read meanwhile so it opens with it (not awaited by the list)
        if (states[mac] != null) lifecycleScope.launch { CarDeviceData.prefetch(connection, device) }
    }

    /** Whether every device that is on has full brightness; false when none is on. */
    private fun isFullBrightness(): Boolean {
        val on = devices.orEmpty().mapNotNull { states[it.macAddress] }.filter { it.isOn == true }
        return on.isNotEmpty() && on.all { (it.brightness ?: 0) >= MAX_BRIGHTNESS }
    }

    /** Sets every device that is on to [brightness]; the others stay off (a brightness would switch them on). */
    private fun dimAll(brightness: Int) {
        devices.orEmpty().filter { states[it.macAddress]?.isOn == true }
            .forEach { change(it, JsonPost(brightness = brightness)) }
    }

    /** Switches every device that answers to [on]. */
    private fun switchAll(on: Boolean) {
        devices.orEmpty().filter { states[it.macAddress] != null }.forEach { change(it, JsonPost(isOn = on)) }
    }

    private fun change(device: Device, patch: JsonPost) {
        switching += device.macAddress
        invalidate()
        lifecycleScope.launch {
            states[device.macAddress] = connection.send(device, patch)
            switching -= device.macAddress
            invalidate()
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
