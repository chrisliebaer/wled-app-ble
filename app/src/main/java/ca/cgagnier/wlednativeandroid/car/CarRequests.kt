package ca.cgagnier.wlednativeandroid.car

import android.content.Context
import android.graphics.Color
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.resolveDeviceName
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.State
import ca.cgagnier.wlednativeandroid.service.DeviceConnectionManager
import ca.cgagnier.wlednativeandroid.service.ble.onBlePageTouched
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

private val logger = Logger.withTag("car.Requests")

private const val RGB_MAX = 255
private const val RGB_CHANNELS = 3

/** Runs a request to the device at [address]; null when it doesn't answer. */
internal suspend fun <T> reach(address: String, request: suspend () -> T?): T? = try {
    request()
} catch (e: CancellationException) {
    throw e
} catch (
    // Network boundary: any failure means the device isn't reachable now
    @Suppress("TooGenericExceptionCaught")
    e: Exception,
) {
    logger.w(e) { "No answer from $address" }
    null
}

/** The only call that changes a device: the new state, or null without an answer. */
internal suspend fun CarConnection.send(device: Device, patch: JsonPost): State? =
    call(device) { postJson(patch.copy(verbose = true)).body }

/**
 * Runs a macro by sending its command rather than its id: WLED ignores a request for the preset that is already
 * active (json.cpp), so a macro that toggles power would only work every other time.
 */
internal suspend fun CarConnection.run(device: Device, macro: CarPreset): State? =
    call(device) { postCommand(macro.command).body }

/** The device's name as the app shows it. */
internal fun Context.carName(device: Device): String =
    resolveDeviceName(device, getString(R.string.default_device_name))

/**
 * A preset as the car shows it: its id and name, and its first segment's effect, palette and colors; or the
 * presets a playlist plays, by id. [content] is the preset as saved.
 */
internal data class CarPreset(
    val id: Int,
    val name: String,
    val effect: Int? = null,
    val palette: Int? = null,
    val colors: List<Int> = emptyList(),
    val playlist: List<Int> = emptyList(),
    val content: JsonObject = JsonObject(emptyMap()),
) {
    /** A macro: a preset with an API command (power, brightness, ...) rather than a light setting or a playlist. */
    val isMacro: Boolean get() = playlist.isEmpty() && "seg" !in content

    /** A macro's command, without the preset's name and quick-load label. */
    val command: JsonObject get() = JsonObject(content - "n" - "ql")
}

/** The named presets in a presets.json, by id; preset 0 is an empty placeholder. */
internal fun JsonObject.carPresets(): List<CarPreset> = entries.mapNotNull { (key, value) ->
    val id = key.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
    val preset = value as? JsonObject ?: return@mapNotNull null
    val name = preset["n"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
    val segment = (preset["seg"] as? JsonArray)?.firstOrNull() as? JsonObject
    val playlist = ((preset["playlist"] as? JsonObject)?.get("ps") as? JsonArray).orEmpty()
        .mapNotNull { it.jsonPrimitive.intOrNull }
    CarPreset(
        id,
        name,
        effect = segment?.get("fx")?.jsonPrimitive?.intOrNull,
        palette = segment?.get("pal")?.jsonPrimitive?.intOrNull,
        colors = (segment?.get("col") as? JsonArray).orEmpty().map { it.rgbColor() },
        playlist = playlist,
        content = preset,
    )
}.sortedBy { it.id }

/** Preset names by id from a presets.json. */
internal fun JsonObject.presetNames(): Map<Int, String> = carPresets().associate { it.id to it.name }

/** A color [red, green, blue(, white)] as a color int; black when it can't be read. */
private fun JsonElement.rgbColor(): Int {
    val channels = (this as? JsonArray)?.map { it.jsonPrimitive.intOrNull?.coerceIn(0, RGB_MAX) ?: 0 }.orEmpty()
    return if (channels.size >= RGB_CHANNELS) Color.rgb(channels[0], channels[1], channels[2]) else Color.BLACK
}

/** A header button that goes straight back to the device list (the first screen). */
internal fun Screen.homeAction(): Action = Action.Builder()
    .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.outline_home_24)).build())
    .setOnClickListener { screenManager.popToRoot() }
    .build()

/** A picker's header: the device's name and the picker's name ([page], a string resource). */
internal fun Context.pageTitle(device: Device, page: Int): String = pageTitle(device, getString(page))

/** A picker's header: the device's name and the picker's name ([page]). */
internal fun Context.pageTitle(device: Device, page: String): String =
    getString(R.string.car_page_title, carName(device), page)

/**
 * Counts each time this screen of [device]'s pages appears (opened, or uncovered by going back) as use of the device,
 * like a touch on the phone's page: a board released after its pages were left unused connects again (see
 * [DeviceScreen]). Android Auto limit: scrolling is handled by the car and not reported to the app.
 */
internal fun <S> S.countAsUse(device: Device) where S : Screen, S : KoinComponent {
    val connectionManager: DeviceConnectionManager = get()
    lifecycle.addObserver(
        object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = connectionManager.onBlePageTouched(device.macAddress)
        },
    )
}

/**
 * Calls [onChange] with [device]'s state whenever it changes while this screen is shown: as received over the open
 * connection, or as broadcast while the board is released (see [DeviceScreen]).
 */
internal fun <S> S.followState(device: Device, onChange: (State) -> Unit) where S : Screen, S : KoinComponent {
    val connectionManager: DeviceConnectionManager = get()
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            connectionManager.allDevicesWithState
                .mapNotNull { devices ->
                    devices.firstOrNull { it.device.macAddress == device.macAddress }
                        ?.takeIf { it.isOnline || it.isNearby }?.state
                }
                .distinctUntilChanged()
                .collect(onChange)
        }
    }
}
