package ca.cgagnier.wlednativeandroid.car

import android.graphics.Color
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

private const val POSITION_MAX = 255f
private const val RGB_MAX = 255
private const val STOP_SIZE = 4
private const val RGB_CHANNELS = 3
private const val HUE_STEP = 137f
private const val FULL_CIRCLE = 360f

/** A palette's colors and where each sits from left (0) to right (1). */
class PaletteColors(val colors: IntArray, val positions: FloatArray)

/**
 * A palette from a /json/palx page: color stops [position, red, green, blue], or "r" (a random color), "c1".."c3"
 * (the segment's colors, [segmentColors]) evenly spread. Follows genPalPrevCss() in the web UI (index.js).
 */
internal fun JsonElement.paletteColors(segmentColors: List<Int>, paletteId: Int): PaletteColors? {
    val stops = this as? JsonArray ?: return null
    if (stops.isEmpty()) return null
    val colors = IntArray(stops.size)
    val positions = FloatArray(stops.size)
    stops.forEachIndexed { i, stop ->
        val evenly = if (stops.size > 1) i.toFloat() / (stops.size - 1) else 0f
        when {
            stop is JsonArray && stop.size >= STOP_SIZE -> {
                val values = stop.map { it.jsonPrimitive.intOrNull?.coerceIn(0, RGB_MAX) ?: 0 }
                positions[i] = values.first() / POSITION_MAX
                val (red, green, blue) = values.drop(1)
                colors[i] = Color.rgb(red, green, blue)
            }

            stop is JsonPrimitive -> {
                positions[i] = evenly
                colors[i] = when (val name = stop.contentOrNull) {
                    "c1", "c2", "c3" -> segmentColors.getOrNull(name[1] - '1') ?: Color.BLACK

                    // The web UI draws random colors too; a fixed hue per stop keeps the tile steady between reads
                    else -> Color.HSVToColor(floatArrayOf((paletteId + i) * HUE_STEP % FULL_CIRCLE, 1f, 1f))
                }
            }

            else -> return null
        }
    }
    return PaletteColors(colors, positions)
}

/** The palettes of all /json/palx pages, by id. */
internal fun List<JsonObject>.paletteStops(): Map<Int, JsonElement> = flatMap { page ->
    (page["p"] as? JsonObject)?.entries.orEmpty().mapNotNull { (key, value) -> key.toIntOrNull()?.let { it to value } }
}.toMap()

/** The segment's colors 1..3 as colors. */
internal fun List<List<Int>>?.segmentColors(): List<Int> = orEmpty().map { rgb ->
    if (rgb.size >= RGB_CHANNELS) Color.rgb(rgb[0], rgb[1], rgb[2]) else Color.BLACK
}
