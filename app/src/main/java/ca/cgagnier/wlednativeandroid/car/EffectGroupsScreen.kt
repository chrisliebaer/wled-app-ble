package ca.cgagnier.wlednativeandroid.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.lifecycleScope
import ca.cgagnier.wlednativeandroid.R
import ca.cgagnier.wlednativeandroid.model.Device
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.text.Collator

/**
 * The device's effects in groups by first letter, A to Z (Android Auto limit: a car list shows at most 100 rows);
 * the group with the current effect ([current]) names it. A group opens its effects in an [EffectPickerScreen].
 */
class EffectGroupsScreen(carContext: CarContext, private val device: Device, private var current: Int?) :
    Screen(carContext),
    KoinComponent {
    private val connection: CarConnection by inject()

    /** Null until read. */
    private var groups: List<EffectGroup>? = null
    private var names: List<String> = emptyList()

    init {
        countAsUse(device)
        followState(device) { state ->
            val effect = state.segment?.firstOrNull()?.effect
            if (effect != current) {
                current = effect
                invalidate()
            }
        }
        lifecycleScope.launch {
            names = CarDeviceData.effects(connection, device).orEmpty()
            groups = effectGroups(names)
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, R.string.car_effect))
            .setStartHeaderAction(Action.BACK)
            .addEndHeaderAction(homeAction())
            .build()
        val template = ListTemplate.Builder().setHeader(header)
        val list = groups ?: return template.setLoading(true).build()
        val items = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.is_offline))
        list.forEach { group ->
            val row = Row.Builder().setTitle(group.label).setBrowsable(true).setOnClickListener {
                screenManager.push(EffectPickerScreen(carContext, device, current, group, names))
            }
            current?.takeIf { it in group.ids }?.let { row.addText(names[it]) }
            items.addItem(row.build())
        }
        return template.setSingleList(items.build()).build()
    }
}

/** Effects whose names start with the letter [label] names, in the order shown. */
class EffectGroup(val label: String, val ids: List<Int>)

/** Most effects in a group. Android Auto limit: a car list shows at most 100 rows, one of them "Other". */
private const val LIST_MAX = 99

/**
 * Groups the effects ([names], id = position) by first letter, A to Z; names that don't start with a letter share one
 * group "#". A letter with more than [LIST_MAX] effects is split ("P 1", "P 2"). Like the web UI (populateEffects() in
 * index.js): sorted by name, reserved ids left out.
 */
internal fun effectGroups(names: List<String>): List<EffectGroup> {
    val collator = Collator.getInstance()
    return names.indices
        .filterNot { names[it].contains("RSVD") }
        .sortedWith { a, b -> collator.compare(names[a], names[b]) }
        .groupBy { names[it].first().let { c -> if (c.isLetter()) c.uppercaseChar() else '#' } }
        .toSortedMap()
        .flatMap { (letter, ids) ->
            val parts = ids.chunked(LIST_MAX)
            parts.mapIndexed { index, part ->
                EffectGroup(if (parts.size == 1) "$letter" else "$letter ${index + 1}", part)
            }
        }
}
