package mihon.presentation.source

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.DialogInterface
import android.icu.util.Calendar
import android.os.Bundle
import android.text.format.DateFormat
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.reader.settings.ColorPickerDialog
import eu.kanade.tachiyomi.ui.browse.extension.details.PluginTextPreferenceDialog
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.showSoftKeyboard
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.ResolverStyle
import java.util.Locale

private val rgbPattern = Regex("#[0-9a-fA-F]{6}")
internal fun pluginRgb(value: String): Int? = value.takeIf(rgbPattern::matches)?.drop(1)?.toInt(16)

internal fun pluginPickedRgb(previous: String, argb: Int): String {
    val rgb = argb and 0xFFFFFF
    return if (rgb == pluginRgb(previous)) previous else "#%06X".format(Locale.ROOT, rgb)
}

@Composable
internal fun PluginColorDialog(title: String, value: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    ColorPickerDialog(title = title, initialColor = pluginRgb(value), onDismiss = onDismiss) { argb ->
        onConfirm(pluginPickedRgb(value, argb))
    }
}

// The SDK supplies a four-digit year, mandatory milliseconds, and a separate explicit UTC offset.
private val wireDateTime = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)
private val wireOffset = Regex("[+-](?:[01][0-9]|2[0-3]):[0-5][0-9]")

// Restored filter presets are only structurally typed; an invalid string is still an editable draft.
internal fun pluginLocalDateTime(value: String): LocalDateTime? {
    val offset = value.drop(23)
    if (offset != "Z" && (offset == "-00:00" || !wireOffset.matches(offset))) return null
    return runCatching { LocalDateTime.parse(value.take(23), wireDateTime) }.getOrNull()?.takeIf { it.year in 1..9999 }
}

private fun String.zoneLabel() = if (endsWith('Z')) "UTC" else "UTC" + drop(23)

internal fun pluginDateTimeLabel(value: String): String {
    val local = pluginLocalDateTime(value)?.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM))
    return if (local == null) value else "$local (${value.zoneLabel()})"
}

internal fun pluginPickedDateTime(value: String, date: LocalDate, hour: Int, minute: Int): String {
    val previous = pluginLocalDateTime(value)
    val time = (previous?.toLocalTime() ?: LocalTime.MIDNIGHT).withHour(hour).withMinute(minute)
    return date.atTime(time).format(wireDateTime) + if (previous == null) "Z" else value.drop(23)
}

@Composable
internal fun PluginDateTimeDialog(title: String, value: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    val initial = remember(value) { pluginLocalDateTime(value) }
    if (initial == null) {
        // A native calendar cannot display a malformed restored value. Never silently substitute today.
        var raw by rememberSaveable(value) { mutableStateOf(value) }
        val valid = pluginLocalDateTime(raw) != null
        PluginTextPreferenceDialog(
            title = title,
            canConfirm = valid,
            onConfirm = { if (valid) onConfirm(raw) },
            onDismiss = onDismiss,
        ) {
            OutlinedTextField(
                value = raw,
                onValueChange = { raw = it },
                singleLine = true,
                isError = !valid,
                supportingText = if (valid) null else ({ Text("YYYY-MM-DDTHH:mm:ss.SSSZ") }),
                modifier = Modifier.fillMaxWidth().showSoftKeyboard(true),
            )
        }
        return
    }

    val context = LocalContext.current
    val confirm by rememberUpdatedState(onConfirm)
    val dismiss by rememberUpdatedState(onDismiss)
    val next = stringResource(MR.strings.onboarding_action_next)
    var selectedDay by rememberSaveable(value) { mutableStateOf<Long?>(null) }
    val day = selectedDay
    val dialog = remember(context, title, value, day) {
        if (day == null) {
            // The platform picker uses the display locale's calendar; the plugin always speaks ISO dates.
            val zone = ZoneId.systemDefault()
            val calendar = Calendar.getInstance(context.resources.configuration.locales[0]).apply {
                timeInMillis = initial.toLocalDate().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            }
            val year = calendar[Calendar.YEAR]
            val month = calendar[Calendar.MONTH]
            val date = calendar[Calendar.DAY_OF_MONTH]
            DatePickerDialog(context, { _, y, m, d ->
                calendar.clear()
                calendar.set(y, m, d, 12, 0, 0)
                selectedDay = Instant.ofEpochMilli(calendar.timeInMillis).atZone(zone).toLocalDate().toEpochDay()
            }, year, month, date).apply {
                datePicker.minDate = LocalDate.of(1, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
                datePicker.maxDate = LocalDate.of(9999, 12, 31).atTime(LocalTime.MAX).atZone(zone)
                    .toInstant().toEpochMilli()
                updateDate(year, month, date)
                setButton(DialogInterface.BUTTON_POSITIVE, next, this)
            }
        } else {
            TimePickerDialog(context, { _, h, m ->
                confirm(pluginPickedDateTime(value, LocalDate.ofEpochDay(day), h, m))
            }, initial.hour, initial.minute, DateFormat.is24HourFormat(context)).apply {
                setTitle("$title (${value.zoneLabel()})")
            }
        }
    }
    // Let the system save and restore its picker state across rotation.
    val restored = rememberSaveable(dialog, saver = Saver<Bundle, Bundle>({ dialog.onSaveInstanceState() }, { it })) {
        Bundle.EMPTY
    }
    DisposableEffect(dialog) {
        dialog.setOnCancelListener { dismiss() }
        if (!restored.isEmpty) dialog.onRestoreInstanceState(restored)
        if (!dialog.isShowing) dialog.show()
        onDispose { dialog.dismiss() }
    }
}
