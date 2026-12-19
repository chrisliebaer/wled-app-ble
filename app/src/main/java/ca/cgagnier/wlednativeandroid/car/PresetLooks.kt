package ca.cgagnier.wlednativeandroid.car

import androidx.car.app.model.CarIcon
import kotlinx.serialization.json.JsonElement

/** Palette 0 ("Default") stands for this one when the effect names none (Segment::setMode() in FX_fcn.cpp). */
private const val PARTY_PALETTE = 6

/** Positions in an effect's metadata (sliders;colors;palette;flags;defaults). */
private const val PALETTE_FIELD = 2
private const val DEFAULTS_FIELD = 4

/**
 * Whether an effect draws with a palette, from its metadata ([metadata], sliders;colors;palette;flags;defaults).
 * Like the web UI (setEffectParameters() in index.js): when the palette field starts with a name, not a number, or
 * when an effect other than Solid (0) has no metadata.
 */
internal fun effectUsesPalette(effect: Int, metadata: String?): Boolean {
    if (metadata.isNullOrEmpty()) return effect != 0
    val paletteField = metadata.split(';').getOrNull(PALETTE_FIELD).orEmpty().substringBefore(',')
    return paletteField.isNotEmpty() && paletteField.toIntOrNull() == null
}

/**
 * How presets look on the strip, from each effect's metadata ([effectData], by id) and the palettes' color stops
 * ([stops], by id). Presets with neither an effect nor colors (brightness, power and other settings) show [utility].
 */
internal class PresetLooks(
    private val effectData: List<String>,
    private val stops: Map<Int, JsonElement>,
    private val utility: CarIcon,
) {
    /** A preset's tile: its look, or for a playlist a band per preset it plays; null when nothing is known. */
    fun picture(preset: CarPreset, byId: Map<Int, CarPreset>): CarIcon? {
        if (preset.playlist.isEmpty() && preset.effect == null && preset.colors.isEmpty()) return utility
        if (preset.playlist.isEmpty()) return look(preset)?.let { paletteTilePicture(it) }
        val looks = preset.playlist.mapNotNull { id -> byId[id]?.let(::look) }
        return looks.takeIf { it.isNotEmpty() }?.let { playlistTilePicture(it) }
    }

    /**
     * The colors a preset shows: the palette its effect draws with, or its first color for effects without a
     * palette. Palette 0 is the effect's own default (its "pal=" default, else Party).
     */
    private fun look(preset: CarPreset): PaletteColors? {
        if (!usesPalette(preset.effect ?: 0)) {
            return preset.colors.firstOrNull()?.let { PaletteColors(intArrayOf(it), floatArrayOf(0f)) }
        }
        val id = paletteDrawn(preset.effect, preset.palette)
        return stops[id]?.paletteColors(preset.colors, id)
    }

    /** Whether [effect] draws with a palette. */
    fun usesPalette(effect: Int): Boolean = effectUsesPalette(effect, effectData.getOrNull(effect))

    /** The palette an effect draws with: [palette], or for palette 0 the effect's own default. */
    fun paletteDrawn(effect: Int?, palette: Int?): Int = palette?.takeIf { it > 0 }
        ?: defaultPalette(effect?.let { effectData.getOrNull(it) }.orEmpty().split(';').getOrNull(DEFAULTS_FIELD))

    /** The "pal=" entry of an effect's defaults, or Party. */
    private fun defaultPalette(defaults: String?): Int = defaults.orEmpty().split(',').map { it.trim() }
        .firstOrNull { it.startsWith("pal=") }?.removePrefix("pal=")
        ?.toIntOrNull()?.takeIf { it > 0 } ?: PARTY_PALETTE
}
