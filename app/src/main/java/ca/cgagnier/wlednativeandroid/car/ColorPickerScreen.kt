package ca.cgagnier.wlednativeandroid.car

import android.graphics.Color
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.SegmentPost
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import kotlin.math.abs
import kotlin.random.Random

/** The web UI's quick colors (index.htm), in its order. */
private val QUICK_COLORS = listOf(
    R.string.car_color_red to 0xFFFF0000.toInt(),
    R.string.car_color_orange to 0xFFFFA000.toInt(),
    R.string.car_color_yellow to 0xFFFFC800.toInt(),
    R.string.car_color_warm_white to 0xFFFFE0A0.toInt(),
    R.string.car_color_white to 0xFFFFFFFF.toInt(),
    R.string.car_color_black to 0xFF000000.toInt(),
    R.string.car_color_pink to 0xFFFF00FF.toInt(),
    R.string.car_color_blue to 0xFF0000FF.toInt(),
    R.string.car_color_cyan to 0xFF00FFC8.toInt(),
    R.string.car_color_green to 0xFF08FF00.toInt(),
)

/** The random color as in the web UI (pC() in index.js): saturation 50..100 %, a hue 50° away from the last one. */
private const val MIN_SATURATION = 0.5f
private const val MIN_HUE_DISTANCE = 50
private const val FULL_CIRCLE = 360

/** The Random tile: a rainbow, like the web UI's button. */
private val RAINBOW = intArrayOf(
    Color.RED,
    0xFFFFA500.toInt(),
    Color.YELLOW,
    Color.GREEN,
    Color.BLUE,
    0xFF800080.toInt(),
)
    .let { colors -> PaletteColors(colors, FloatArray(colors.size) { it / (colors.size - 1f) }) }

/**
 * The web UI's quick colors and Random as tiles; the current one ([current]) has a ring. A tap sets the main color of
 * the first segment and goes back.
 */
class ColorPickerScreen(carContext: CarContext, private val device: Device, private var current: Int?) :
    Screen(carContext),
    KoinComponent {
    init {
        countAsUse(device)
        followState(device) { state ->
            val color = state.segment?.firstOrNull()?.colors.segmentColors().firstOrNull()
            if (color != current) {
                current = color
                invalidate()
            }
        }
    }

    private val connection: CarConnection by inject()

    /** The color being set, shown as loading; -1 while Random is being set. */
    private var applying: Int? = null

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, R.string.car_color))
            .setStartHeaderAction(Action.BACK)
            .addEndHeaderAction(homeAction())
            .build()
        val items = ItemList.Builder()
        QUICK_COLORS.forEachIndexed { index, (name, color) ->
            val item = GridItem.Builder().setTitle(carContext.getString(name))
            if (applying == index) {
                item.setLoading(true)
            } else {
                item.setImage(colorTilePicture(color, color == current), GridItem.IMAGE_TYPE_LARGE)
                    .setOnClickListener { select(index, color) }
            }
            items.addItem(item.build())
        }
        val random = GridItem.Builder().setTitle(carContext.getString(R.string.car_color_random))
        if (applying == RANDOM) {
            random.setLoading(true)
        } else {
            random.setImage(paletteTilePicture(RAINBOW), GridItem.IMAGE_TYPE_LARGE)
                .setOnClickListener { select(RANDOM, randomColor()) }
        }
        items.addItem(random.build())
        // Android Auto limit: no free color choice in the car, only the quick colors; a note that any color can still
        // be chosen on the phone
        items.addItem(
            GridItem.Builder()
                .setTitle(carContext.getString(R.string.car_color_custom))
                .setText(carContext.getString(R.string.car_color_custom_where))
                .setImage(
                    CarIcon.Builder(
                        IconCompat.createWithResource(carContext, R.drawable.outline_smartphone_24),
                    ).build(),
                    GridItem.IMAGE_TYPE_ICON,
                )
                .build(),
        )
        return GridTemplate.Builder().setHeader(header).setSingleList(items.build()).build()
    }

    private fun select(index: Int, color: Int) {
        applying = index
        invalidate()
        lifecycleScope.launch {
            val rgb = listOf(Color.red(color), Color.green(color), Color.blue(color))
            connection.send(device, JsonPost(segments = listOf(SegmentPost(colors = listOf(rgb)))))
            screenManager.pop()
        }
    }

    private companion object {
        const val RANDOM = -1

        /** Hue of the last random color, so the next one differs visibly. */
        var lastHue = 0

        fun randomColor(): Int {
            var hue: Int
            do {
                hue = Random.nextInt(FULL_CIRCLE)
            } while (abs(hue - lastHue) < MIN_HUE_DISTANCE)
            lastHue = hue
            val saturation = MIN_SATURATION + Random.nextFloat() * (1 - MIN_SATURATION)
            return Color.HSVToColor(floatArrayOf(hue.toFloat(), saturation, 1f))
        }
    }
}
