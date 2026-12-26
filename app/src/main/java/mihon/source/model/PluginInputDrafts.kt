package mihon.source.model

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.toPersistentList
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.roundToInt

internal fun Double.pluginNumberText(): String = toBigDecimal().stripTrailingZeros().toPlainString()

// A step of 1 starting at 0.5 still requires a decimal keyboard.
internal val PluginInputNode.Field.wholeNumbersOnly: Boolean
    get() = step != null && step % 1.0 == 0.0 && (min ?: 0.0) % 1.0 == 0.0

/** Keep partial input local. Never enable Apply/Save for a value the V3 field rejects. */
internal data class PluginNumberDraft(val text: String) {
    fun candidate(field: PluginInputNode.Field, locale: Locale = Locale.getDefault()): PluginInputValue.NumberValue? {
        val number = text.toDoubleOrNull() ?: run {
            val separator = DecimalFormatSymbols.getInstance(locale).decimalSeparator
            if (separator == '.' || separator !in text) return null
            text.replace(separator, '.').toDoubleOrNull()
        } ?: return null
        if (!number.isFinite()) return null
        if ((field.min != null && number < field.min) || (field.max != null && number > field.max)) return null
        field.step?.let { if (!isAlignedStep((number - (field.min ?: 0.0)) / it)) return null }
        return PluginInputValue.NumberValue(number)
    }
}

// The V3 SDK accepts floating-point step counts within this absolute tolerance.
private const val STEP_TOLERANCE = 1e-8
private fun isAlignedStep(count: Double) = count.isFinite() && abs(count - round(count)) <= STEP_TOLERANCE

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

/** Incomplete editor text stays in the UI until explicitly confirmed. */
data class PluginPendingText(val text: String, val tokenIndex: Int? = null)

internal fun commitPluginToken(
    values: PersistentList<String>,
    editing: Int?,
    text: String,
    suggestion: Boolean = false,
): PersistentList<String> {
    if (editing != null && values.getOrNull(editing) == text) return values
    val remaining = if (editing != null && editing in values.indices) values.removeAt(editing) else values
    val added = if (suggestion) addPluginSuggestionValue(remaining, text) else addPluginTextValues(remaining, text)
    if (editing == null || editing !in values.indices) return added
    return remaining.addAll(editing, added.subList(remaining.size, added.size))
}

/** The native slider moves in integer coordinates; plugin values stay within the declared Double range. */
internal class PluginRangeControl private constructor(
    private val min: Double,
    private val max: Double,
    private val step: Double?,
    private val intervals: Double,
) {
    // A Material slider uses Float positions: all integer track coordinates below this limit are exact.
    val track = 0..if (step == null) MAX_TRACK_INDEX else intervals.coerceAtMost(MAX_TRACK_INDEX.toDouble()).toInt()

    // Limit drawn tick marks; snapping below still respects every authored step.
    val marks = if (step != null && intervals <= 100) (intervals.toInt() - 1).coerceAtLeast(0) else 0

    fun index(value: Double): Int = (position(value).toDouble() * track.last).roundToInt()

    fun valueAtIndex(index: Int): PluginInputValue.NumberValue {
        val position = index.coerceIn(track)
        return if (step != null && intervals == track.last.toDouble()) {
            PluginInputValue.NumberValue(valueAtStep(position.toDouble(), step))
        } else {
            valueAt(position.toDouble() / track.last)
        }
    }

    private fun valueAtStep(index: Double, step: Double) = (min + index * step).coerceIn(min, max)

    private fun position(value: Double): Float {
        val upper = if (step == null) max else valueAtStep(intervals, step)
        return ((value - min) / (upper - min)).coerceIn(0.0, 1.0).toFloat()
    }

    private fun valueAt(fraction: Double): PluginInputValue.NumberValue {
        val value = if (step != null) {
            valueAtStep(round(fraction * intervals), step)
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
        private const val MAX_TRACK_INDEX = 1 shl 24

        private fun intervalCount(span: Double, step: Double): Double {
            val count = span / step
            return if (isAlignedStep(count)) round(count) else floor(count)
        }

        fun isFixed(field: PluginInputNode.Field): Boolean {
            val min = field.min ?: return false
            val max = field.max ?: return false
            return min == max || field.step?.let { intervalCount(max - min, it) == 0.0 } == true
        }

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
                intervalCount(span, step).takeIf { it.isFinite() && it >= 1 } ?: return null
            }
            val control = PluginRangeControl(min, max, step, intervals)
            // With a large origin a nominal tick may round to a value the SDK rejects.
            if (step != null && maxOf(Math.ulp(min), Math.ulp(max)) / step > STEP_TOLERANCE) {
                if (intervals > 10_000) return null
                for (tick in 1..intervals.toInt()) {
                    val count = (control.valueAtStep(tick.toDouble(), step) - min) / step
                    if (abs(count - tick) > STEP_TOLERANCE) return null
                }
            }
            return control
        }
    }
}
