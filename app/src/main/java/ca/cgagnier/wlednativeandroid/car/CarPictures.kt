package ca.cgagnier.wlednativeandroid.car

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.car.app.model.CarIcon
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import ca.cgagnier.wlednativeandroid.R

// Android Auto limit: the car tints icons only with colors that pass its contrast check, and header buttons ignore
// tints. Everything that needs an exact color is therefore drawn into a picture here.

/** Size of the pictures, and the shares of a status picture's height for the symbol and the label below it. */
private const val PICTURE_PX = 192

/** Most presets a playlist's tile shows. */
private const val PLAYLIST_BANDS = 6

/** The gap between a playlist's bands: about one screen pixel, as the car shows the tile about a third this size. */
private const val PLAYLIST_GAP_SHARE = 3f / 192
private const val SYMBOL_SHARE = 0.52f
private const val LABEL_SHARE = 0.38f

/** Room left around a button's symbol for the glow, the glow's blur radius (shares of the picture) and strength. */
private const val GLOW_INSET_SHARE = 0.12f
private const val GLOW_RADIUS_SHARE = 0.08f
private const val GLOW_LAYERS = 2

/** A preset tile: corner radius and the active preset's ring (shares of the picture). */
private const val TILE_CORNER_SHARE = 0.18f
private const val TILE_RING_SHARE = 0.06f
private const val TILE_RING_GAP_SHARE = 0.05f

internal const val OFF_COLOR = 0xFFFFFFFF.toInt()
internal const val OFFLINE_COLOR = 0xFF8A8A8A.toInt()

/** The power buttons: white while on, grey when off. */
internal const val POWER_ON_COLOR = 0xFFFFFFFF.toInt()
internal const val POWER_OFF_COLOR = 0xFF8A8A8A.toInt()

/** The brightness buttons: the two levels and their colors (dim and bright orange). */
internal const val HALF_BRI = 128
internal const val FULL_BRI = 255
internal const val HALF_BRI_COLOR = 0xFF8C5400.toInt()
internal const val FULL_BRI_COLOR = 0xFFFF9800.toInt()

/**
 * The [drawable] symbol (power, or offline) with [label] below it, both in [color]. Android Auto limit: a row has one
 * image and no buttons, so the label is drawn into the picture.
 */
internal fun Context.statusPicture(drawable: Int, label: String, color: Int): CarIcon {
    val bitmap = createBitmap(PICTURE_PX, PICTURE_PX)
    val canvas = Canvas(bitmap)
    val symbolSize = (PICTURE_PX * SYMBOL_SHARE).toInt()
    val left = (PICTURE_PX - symbolSize) / 2
    ContextCompat.getDrawable(this, drawable)?.mutate()?.apply {
        setTint(color)
        setBounds(left, 0, left + symbolSize, symbolSize)
        draw(canvas)
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = PICTURE_PX * LABEL_SHARE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    // A longer label ("Offline") is made smaller to fit the picture's width
    val width = paint.measureText(label)
    if (width > PICTURE_PX) paint.textSize *= PICTURE_PX / width
    canvas.drawText(label, PICTURE_PX / 2f, PICTURE_PX - paint.descent(), paint)
    return CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
}

/** The power button: white with a soft glow while [on], grey otherwise. */
internal fun Context.powerButtonPicture(on: Boolean): CarIcon {
    val color = if (on) POWER_ON_COLOR else POWER_OFF_COLOR
    val symbol = buttonBitmap(R.drawable.outline_power_settings_new_24, color)
    if (!on) return CarIcon.Builder(IconCompat.createWithBitmap(symbol)).build()

    val result = createBitmap(PICTURE_PX, PICTURE_PX)
    val canvas = Canvas(result)
    val halo = Paint().apply {
        maskFilter = BlurMaskFilter(PICTURE_PX * GLOW_RADIUS_SHARE, BlurMaskFilter.Blur.NORMAL)
    }
    val offset = IntArray(2)
    val shadow = symbol.extractAlpha(halo, offset)
    val haloPaint = Paint().apply { this.color = color }
    repeat(GLOW_LAYERS) { canvas.drawBitmap(shadow, offset[0].toFloat(), offset[1].toFloat(), haloPaint) }
    canvas.drawBitmap(symbol, 0f, 0f, null)
    return CarIcon.Builder(IconCompat.createWithBitmap(result)).build()
}

/** The brightness button: bright orange at [full] brightness, dim orange otherwise. */
internal fun Context.brightnessButtonPicture(full: Boolean): CarIcon = CarIcon.Builder(
    IconCompat.createWithBitmap(
        buttonBitmap(R.drawable.wled_brightness_24, if (full) FULL_BRI_COLOR else HALF_BRI_COLOR),
    ),
).build()

private fun Context.buttonBitmap(drawable: Int, color: Int) = createBitmap(PICTURE_PX, PICTURE_PX).also {
    val inset = (PICTURE_PX * GLOW_INSET_SHARE).toInt()
    ContextCompat.getDrawable(this, drawable)?.mutate()?.apply {
        setTint(color)
        setBounds(inset, inset, PICTURE_PX - inset, PICTURE_PX - inset)
        draw(Canvas(it))
    }
}

/** A tile in one [color] (a preset, or a segment's color), with a white ring around it when it is [active]. */
internal fun colorTilePicture(color: Int, active: Boolean = false): CarIcon =
    tilePicture(active) { fill -> fill.color = color }

/**
 * A palette's tile: its colors from left to right, like the band in the web UI squeezed into a square, with a white
 * ring around it when it is [active].
 */
internal fun paletteTilePicture(palette: PaletteColors, active: Boolean = false): CarIcon =
    tilePicture(active) { fill -> fill.set(lookPaint(palette)) }

/** A white symbol ([drawable]) the size of a tile, for rows next to rows with tiles. */
internal fun Context.symbolTilePicture(drawable: Int): CarIcon {
    val bitmap = createBitmap(PICTURE_PX, PICTURE_PX)
    val inset = (PICTURE_PX * (TILE_RING_SHARE + TILE_RING_GAP_SHARE)).toInt()
    ContextCompat.getDrawable(this, drawable)?.mutate()?.apply {
        setTint(POWER_ON_COLOR)
        setBounds(inset, inset, PICTURE_PX - inset, PICTURE_PX - inset)
        draw(Canvas(bitmap))
    }
    return CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
}

/** A playlist's tile: a band per preset it plays ([looks], the first [PLAYLIST_BANDS]), top to bottom. */
internal fun playlistTilePicture(looks: List<PaletteColors>): CarIcon {
    val bands = looks.take(PLAYLIST_BANDS)
    return tilePicture(active = false, draw = { canvas, area ->
        // The bands are separated by a see-through gap
        val gap = PICTURE_PX * PLAYLIST_GAP_SHARE
        val height = (area.height() - gap * (bands.size - 1)) / bands.size
        bands.forEachIndexed { index, look ->
            val top = area.top + index * (height + gap)
            canvas.drawRect(RectF(area.left, top, area.right, top + height), lookPaint(look))
        }
    })
}

/** Fills with a palette's colors from left to right. */
private fun lookPaint(palette: PaletteColors) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    if (palette.colors.size == 1) {
        color = palette.colors[0]
    } else {
        shader = LinearGradient(
            0f,
            0f,
            PICTURE_PX.toFloat(),
            0f,
            palette.colors,
            palette.positions,
            Shader.TileMode.CLAMP,
        )
    }
}

/**
 * A rounded square filled by [paint], or drawn by [draw] (clipped to the square), with a white ring around it when it
 * is [active].
 */
private fun tilePicture(
    active: Boolean,
    draw: ((Canvas, RectF) -> Unit)? = null,
    paint: (Paint) -> Unit = {},
): CarIcon {
    val bitmap = createBitmap(PICTURE_PX, PICTURE_PX)
    val canvas = Canvas(bitmap)
    val ring = PICTURE_PX * TILE_RING_SHARE
    val inset = ring + PICTURE_PX * TILE_RING_GAP_SHARE
    val corner = PICTURE_PX * TILE_CORNER_SHARE
    val fill = Paint(Paint.ANTI_ALIAS_FLAG).also(paint)
    val area = RectF(inset, inset, PICTURE_PX - inset, PICTURE_PX - inset)
    if (draw == null) {
        canvas.drawRoundRect(area, corner, corner, fill)
    } else {
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(area, corner, corner, Path.Direction.CW) })
        draw(canvas, area)
        canvas.restore()
    }
    if (active) {
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = POWER_ON_COLOR
            style = Paint.Style.STROKE
            strokeWidth = ring
        }
        val half = ring / 2
        canvas.drawRoundRect(
            RectF(half, half, PICTURE_PX - half, PICTURE_PX - half),
            corner + inset,
            corner + inset,
            stroke,
        )
    }
    return CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
}
