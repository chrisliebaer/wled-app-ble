package ca.cgagnier.wlednativeandroid.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.Template
import androidx.lifecycle.lifecycleScope
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.wledapi.JsonPost
import ca.cgagnier.wlednativeandroid.model.wledapi.SegmentPost
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.text.Collator

/**
 * The device's palettes as tiles in their colors; the current one ([current]) has a ring. A tap sets the palette of
 * the first segment and goes back. [segmentColors] fill the palettes made from the segment's colors.
 */
class PalettePickerScreen(
    carContext: CarContext,
    private val device: Device,
    private var current: Int?,
    private var segmentColors: List<Int>,
) : Screen(carContext),
    KoinComponent {
    private val connection: CarConnection by inject()

    /** Null until read. */
    private var names: List<String>? = null
    private var stops: Map<Int, JsonElement> = emptyMap()

    /** The palette being set, shown as loading. */
    private var applying: Int? = null

    init {
        countAsUse(device)
        followState(device) { state ->
            val segment = state.segment?.firstOrNull()
            val colors = segment?.colors.segmentColors()
            if (segment?.palette != current || colors != segmentColors) {
                current = segment?.palette
                segmentColors = colors
                invalidate()
            }
        }
        lifecycleScope.launch {
            names = CarDeviceData.palettes(connection, device).orEmpty()
            stops = CarDeviceData.paletteStops(connection, device).orEmpty()
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, R.string.car_palette))
            .setStartHeaderAction(Action.BACK)
            .addEndHeaderAction(homeAction())
            .build()
        val template = GridTemplate.Builder().setHeader(header)
        val list = names ?: return template.setLoading(true).build()
        val items = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.is_offline))
        // Like the web UI (populatePalettes() in index.js): Default first, the others by name
        val collator = Collator.getInstance()
        val order = list.indices.drop(1).sortedWith { a, b -> collator.compare(list[a], list[b]) }
        (listOfNotNull(list.indices.firstOrNull()) + order).forEach { items.addItem(tile(it, list[it])) }
        return template.setSingleList(items.build()).build()
    }

    private fun tile(id: Int, name: String): GridItem {
        val item = GridItem.Builder().setTitle(name)
        if (id == applying) return item.setLoading(true).build()
        val colors = stops[id]?.paletteColors(segmentColors, id)
        val active = id == current
        val picture = colors?.let { paletteTilePicture(it, active) } ?: colorTilePicture(NO_PALETTE_COLOR, active)
        return item.setImage(picture, GridItem.IMAGE_TYPE_LARGE).setOnClickListener { select(id) }.build()
    }

    private fun select(id: Int) {
        applying = id
        invalidate()
        lifecycleScope.launch {
            connection.send(device, JsonPost(segments = listOf(SegmentPost(palette = id))))
            screenManager.pop()
        }
    }

    private companion object {
        /** A palette whose colors couldn't be read. */
        const val NO_PALETTE_COLOR = 0xFF5F6368.toInt()
    }
}
