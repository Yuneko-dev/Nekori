package eu.kanade.presentation.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.viewer.text.shared.TtsSleepTimer
import tachiyomi.i18n.MR
import tachiyomi.i18n.novel.TDMR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Sets the TTS sleep timer: a time spent speaking, or a number of chapters to finish.
 * [autoNextChapter] tells whether TTS goes on to the next chapter by itself.
 */
@Composable
fun TtsSleepTimerDialog(
    timer: TtsSleepTimer.State,
    autoNextChapter: Boolean,
    onStart: (TtsSleepTimer.Request) -> Unit,
    onCancelTimer: () -> Unit,
    onDismiss: () -> Unit,
) {
    var byChapters by remember { mutableStateOf(timer is TtsSleepTimer.State.Chapters) }
    var hours by remember { mutableStateOf("0") }
    var minutes by remember { mutableStateOf("30") }
    var chapters by remember { mutableStateOf("1") }
    var invalid by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(TDMR.strings.tts_sleep_timer)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (timer) {
                    is TtsSleepTimer.State.Time -> Text(
                        stringResource(
                            TDMR.strings.tts_sleep_timer_left_time,
                            TtsSleepTimer.formatRemaining(timer.remainingMs),
                        ),
                    )
                    is TtsSleepTimer.State.Chapters -> Text(
                        stringResource(TDMR.strings.tts_sleep_timer_left_chapters, timer.remaining),
                    )
                    TtsSleepTimer.State.Off -> {}
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !byChapters,
                        onClick = {
                            byChapters = false
                            invalid = false
                        },
                        label = { Text(stringResource(TDMR.strings.tts_sleep_timer_time)) },
                    )
                    FilterChip(
                        selected = byChapters,
                        onClick = {
                            byChapters = true
                            invalid = false
                        },
                        label = { Text(stringResource(TDMR.strings.tts_sleep_timer_chapters)) },
                    )
                }
                if (byChapters) {
                    OutlinedTextField(
                        value = chapters,
                        onValueChange = {
                            chapters = it
                            invalid = false
                        },
                        label = { Text(stringResource(TDMR.strings.tts_sleep_timer_chapter_count)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (!autoNextChapter) {
                        Text(
                            stringResource(TDMR.strings.tts_sleep_timer_auto_next_needed),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hours,
                            onValueChange = {
                                hours = it
                                invalid = false
                            },
                            label = { Text(stringResource(TDMR.strings.tts_sleep_timer_hours)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = minutes,
                            onValueChange = {
                                minutes = it
                                invalid = false
                            },
                            label = { Text(stringResource(TDMR.strings.tts_sleep_timer_minutes)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (invalid) {
                    Text(
                        stringResource(
                            if (byChapters) {
                                TDMR.strings.tts_sleep_timer_invalid_chapters
                            } else {
                                TDMR.strings.tts_sleep_timer_invalid_time
                            },
                        ),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val request = if (byChapters) {
                        TtsSleepTimer.chaptersRequest(chapters)
                    } else {
                        TtsSleepTimer.timeRequest(hours, minutes)
                    }
                    if (request == null) {
                        invalid = true
                    } else {
                        onStart(request)
                        onDismiss()
                    }
                },
            ) {
                Text(stringResource(TDMR.strings.tts_sleep_timer_start))
            }
        },
        dismissButton = {
            if (timer != TtsSleepTimer.State.Off) {
                TextButton(
                    onClick = {
                        onCancelTimer()
                        onDismiss()
                    },
                ) {
                    Text(stringResource(TDMR.strings.tts_sleep_timer_cancel))
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            }
        },
    )
}
