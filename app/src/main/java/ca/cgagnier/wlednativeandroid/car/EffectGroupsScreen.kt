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
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.text.Collator

/**
 * The device's effects in groups by first letter (Android Auto limit: a car list shows at most 100 rows); the group
 * with the current effect ([current]) names it. A group opens its effects in an [EffectPickerScreen].
 */
class EffectGroupsScreen(carContext: CarContext, private val device: Device, private val current: Int?) :
    Screen(carContext),
    KoinComponent {
    private val deviceApiFactory: DeviceApiFactory by inject()

    /** Null until read. */
    private var groups: List<EffectGroup>? = null
    private var names: List<String> = emptyList()

    init {
        lifecycleScope.launch {
            names = CarDeviceData.effects(deviceApiFactory, device).orEmpty()
            groups = effectGroups(names)
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val header = Header.Builder()
            .setTitle(carContext.pageTitle(device, R.string.car_effect))
            .setStartHeaderAction(Action.BACK)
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

/** Effects whose names start with the letters [label] names, in the order shown. */
class EffectGroup(val label: String, val ids: List<Int>)

/** Most effects in a group. Android Auto limit: a car list shows at most 100 rows, one of them "Other". */
private const val LIST_MAX = 99

/** Fewest groups, so each stays short enough to scroll through. */
private const val MIN_GROUPS = 3

/**
 * Splits the effects ([names], id = position) into groups at first-letter boundaries, as even as possible and each
 * within [LIST_MAX] rows. Like the web UI (populateEffects() in index.js): Solid first, the others by name, reserved
 * ids left out.
 */
internal fun effectGroups(names: List<String>): List<EffectGroup> {
    if (names.isEmpty()) return emptyList()
    val collator = Collator.getInstance()
    val sorted = names.indices.drop(1)
        .filterNot { names[it].contains("RSVD") }
        .sortedWith { a, b -> collator.compare(names[a], names[b]) }
    // Runs of effects with the same first letter; digits and signs share one key
    val runs = sorted.groupBy { names[it].first().let { c -> if (c.isLetter()) c.uppercaseChar() else '#' } }
        .toList()
    val sizes = runs.map { it.second.size }.toMutableList().also { it[0]++ } // Solid joins the first group
    val count = maxOf(MIN_GROUPS, (sizes.sum() + LIST_MAX - 1) / LIST_MAX).coerceAtMost(runs.size)
    val cuts = evenCuts(sizes, count)
    return (listOf(0) + cuts + runs.size).zipWithNext().mapIndexed { index, (from, to) ->
        val part = runs.subList(from, to)
        val first = part.first().first
        val last = part.last().first
        val label = if (first == last) "$first" else "$first–$last"
        val ids = part.flatMap { it.second }
        EffectGroup(label, if (index == 0) listOf(0) + ids else ids)
    }
}

/**
 * Where to cut [sizes] into [count] consecutive parts so the largest part is as small as possible, then the parts
 * as even as possible; the cut positions, in order.
 */
private fun evenCuts(sizes: List<Int>, count: Int): List<Int> {
    var best: Pair<List<Int>, Pair<Int, Int>>? = null
    fun search(cuts: List<Int>, from: Int) {
        if (cuts.size == count - 1) {
            val parts = (listOf(0) + cuts + sizes.size).zipWithNext { a, b -> sizes.subList(a, b).sum() }
            val score = parts.max() to parts.max() - parts.min()
            val current = best?.second
            if (current == null || compareValuesBy(score, current, { it.first }, { it.second }) < 0) {
                best = cuts to score
            }
            return
        }
        for (cut in from until sizes.size) search(cuts + cut, cut + 1)
    }
    search(emptyList(), 1)
    return best?.first.orEmpty()
}
