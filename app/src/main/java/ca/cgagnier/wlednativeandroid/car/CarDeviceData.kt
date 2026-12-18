package ca.cgagnier.wlednativeandroid.car

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Names and palette colors of each device, by MAC address. They only change with a firmware update, so they are
 * read once while the app runs.
 */
internal object CarDeviceData {
    private val effects = mutableMapOf<String, List<String>>()
    private val palettes = mutableMapOf<String, List<String>>()
    private val paletteStops = mutableMapOf<String, Map<Int, JsonElement>>()
    private val effectData = mutableMapOf<String, List<String>>()
    private val presets = mutableMapOf<String, JsonObject>()

    /** What is known of a device without asking it; null where nothing was read yet. */
    class Known(
        val presets: JsonObject?,
        val effects: List<String>?,
        val palettes: List<String>?,
        val paletteStops: Map<Int, JsonElement>?,
        val effectData: List<String>?,
    )

    fun known(device: Device): Known = device.macAddress.let {
        Known(presets[it], effects[it], palettes[it], paletteStops[it], effectData[it])
    }

    /** The device's presets.json, always read again (presets change); null without an answer. */
    suspend fun presets(api: DeviceApiFactory, device: Device): JsonObject? =
        reach(device.address) { api.create(device).getPresets().body }?.also { presets[device.macAddress] = it }

    /** Reads what a device's screen and pickers show, so they open with it. */
    suspend fun prefetch(api: DeviceApiFactory, device: Device) {
        effects(api, device)
        palettes(api, device)
        effectData(api, device)
        paletteStops(api, device)
    }

    suspend fun effects(api: DeviceApiFactory, device: Device): List<String>? = effects[device.macAddress]
        ?: reach(device.address) { api.create(device).getEffects().body }?.also { effects[device.macAddress] = it }

    suspend fun palettes(api: DeviceApiFactory, device: Device): List<String>? = palettes[device.macAddress]
        ?: reach(device.address) { api.create(device).getPalettes().body }?.also { palettes[device.macAddress] = it }

    /** Each effect's metadata (sliders;colors;palette;flags;defaults), by id. */
    suspend fun effectData(api: DeviceApiFactory, device: Device): List<String>? = effectData[device.macAddress]
        ?: reach(device.address) { api.create(device).getEffectData().body }
            ?.also { effectData[device.macAddress] = it }

    /** Every palette's color stops; null when a page could not be read. */
    suspend fun paletteStops(api: DeviceApiFactory, device: Device): Map<Int, JsonElement>? {
        paletteStops[device.macAddress]?.let { return it }
        val first = readPage(api, device, 0) ?: return null
        val last = first["m"]?.jsonPrimitive?.intOrNull ?: 0
        val pages = listOf(first) + (1..last).map { readPage(api, device, it) ?: return null }
        return pages.paletteStops().also { paletteStops[device.macAddress] = it }
    }

    private suspend fun readPage(api: DeviceApiFactory, device: Device, page: Int): JsonObject? =
        reach(device.address) { api.create(device).getPaletteColors(page).body }
}
