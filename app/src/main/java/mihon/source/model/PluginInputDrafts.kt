package mihon.source.model

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.toPersistentList
import kotlin.math.floor
import kotlin.math.round

/** Retains intermediate text and full Double precision; it is not the API's bounds/step validator. */
internal data class PluginNumberDraft(val text: String) {
    fun candidate(): PluginInputValue.NumberValue? = text.toDoubleOrNull()?.takeIf { it.isFinite() }
        ?.let { PluginInputValue.NumberValue(it) }
}

/** New user entries follow the existing MultiText paste policy. Received arrays are not normalized. */
internal fun addPluginTextValues(current: PersistentList<String>, text: String): PersistentList<String> {
    val result = current.toMutableList()
    text.lineSequence().forEach { line ->
        val value = line.trim()
        if (value.isNotEmpty() && value !in result) result.add(value)
    }
    return result.toPersistentList()
}

/** A provider option is one exact value, not user-typed newline paste or a display label. */
internal fun addPluginSuggestionValue(current: PersistentList<String>, value: String): PersistentList<String> =
    if (value in current) current else current.add(value)

/** A slider is optional UI, never the sole representation of a number or invented missing bounds. */
internal class PluginRangeControl private constructor(
    private val min: Double,
    private val max: Double,
    private val step: Double?,
    private val intervals: Double,
) {
    fun position(value: Double): Float {
        val upper = if (step == null) max else min + intervals * step
        return ((value - min) / (upper - min)).coerceIn(0.0, 1.0).toFloat()
    }

    fun candidate(position: Float): PluginInputValue.NumberValue {
        val fraction = position.coerceIn(0f, 1f).toDouble()
        val value = if (step != null) {
            min + round(fraction * intervals) * step
        } else {
            when (fraction) {
                0.0 -> min
                1.0 -> max
                else -> min + fraction * (max - min)
            }
        }
        return PluginInputValue.NumberValue(value)
    }

    companion object {
        fun from(field: PluginInputNode.Field): PluginRangeControl? {
            if (field.type != PluginInputKind.RANGE) return null
            val min = field.min ?: return null
            val max = field.max ?: return null
            val span = max - min
            if (!min.isFinite() || !max.isFinite() || !span.isFinite() || span <= 0) return null
            val step = field.step
            val intervals = if (step == null) {
                0.0
            } else {
                if (!step.isFinite() || step <= 0) return null
                floor(span / step).takeIf { it.isFinite() && it in 1.0..10_000.0 } ?: return null
            }
            return PluginRangeControl(min, max, step, intervals)
        }
    }
}
