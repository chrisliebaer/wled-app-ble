package ca.cgagnier.wlednativeandroid.car

import androidx.core.graphics.ColorUtils

/**
 * Lowest relative luminance (0 = black, 1 = white) a tint needs on the car's dark background. Android Auto limit: it
 * replaces custom colors that fail its contrast check with white; in tests pure red (0.21) and blue (0.07) failed,
 * magenta (0.28) passed. The exact limit isn't published, so this keeps a margin.
 */
private const val MIN_LUMINANCE = 0.3
private const val BLEND_STEP = 0.05f
private const val WHITE = 0xFFFFFFFF.toInt()

/** [color] mixed with white in small steps until it is bright enough for [MIN_LUMINANCE]; its hue stays the same. */
internal fun carReadableColor(color: Int): Int {
    var ratio = 0f
    var result = color
    while (ColorUtils.calculateLuminance(result) < MIN_LUMINANCE && ratio < 1f) {
        ratio += BLEND_STEP
        result = ColorUtils.blendARGB(color, WHITE, ratio)
    }
    return result
}
