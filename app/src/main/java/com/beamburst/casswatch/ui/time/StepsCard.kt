package com.beamburst.casswatch.ui.time

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.beamburst.casswatch.R
import com.beamburst.casswatch.theme.Spacing
import com.beamburst.casswatch.ui.common.AppCard
import com.beamburst.casswatch.ui.common.AppText
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

/** Home card: today's steps against the goal, today by hour, and the last 7 days. */
@Composable
fun StepsCard(
    modifier: Modifier,
    stepsViewModel: StepsViewModel = hiltViewModel(),
) {
    val history by stepsViewModel.history.collectAsState()
    var today by remember { mutableStateOf(LocalDate.now()) }
    LaunchedEffect(today) {
        // Roll "today" over at midnight while the screen stays open.
        val now = LocalDateTime.now()
        delay(Duration.between(now, today.plusDays(1).atStartOfDay()).toMillis().coerceAtLeast(1_000))
        today = LocalDate.now()
    }
    val model = history?.let { stepsChartModel(it, today) } ?: return
    StepsCardContent(modifier, model, onSettingsChange = stepsViewModel::setStepSettings)
}

@Composable
internal fun StepsCardContent(
    modifier: Modifier,
    model: StepsChartModel,
    onSettingsChange: (reminder: Boolean?, goal: Int?) -> Unit = { _, _ -> },
) {
    var settingsOpen by remember { mutableStateOf(false) }
    if (settingsOpen) {
        StepSettingsDialog(
            reminder = model.reminder,
            goal = model.goalSetting,
            onDismiss = { settingsOpen = false },
            onSave = { reminder, goal ->
                settingsOpen = false
                onSettingsChange(reminder, goal)
            },
        )
    }
    val numbers = remember { NumberFormat.getIntegerInstance() }
    AppCard(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AppText(
                    text = stringResource(R.string.steps_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { settingsOpen = true }, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Outlined.Tune,
                        contentDescription = stringResource(R.string.steps_settings),
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (model.profilePending) {
                AppText(
                    text = stringResource(R.string.steps_settings_pending),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val steps = model.todaySteps?.let(numbers::format) ?: "–"
            AppText(
                text = model.goal?.let { stringResource(R.string.steps_today_of_goal, steps, numbers.format(it)) }
                    ?: stringResource(R.string.steps_today, steps),
                style = MaterialTheme.typography.headlineSmall,
            )
            if (model.goal != null && model.goal > 0) {
                LinearProgressIndicator(
                    progress = { ((model.todaySteps ?: 0).toFloat() / model.goal).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            var selectedHour by remember(model.hourly) { mutableStateOf<Int?>(null) }
            ChartHeader(
                title = stringResource(R.string.steps_by_hour),
                value = selectedHour?.let { h ->
                    stringResource(R.string.steps_hour_value, h, (h + 1) % 24, model.hourly[h]?.let(numbers::format) ?: "–")
                },
            )
            if (model.hourly.any { it != null }) {
                BarChart(
                    values = model.hourly,
                    goalLine = null,
                    selected = selectedHour,
                    onSelect = { selectedHour = it.takeIf { i -> i != selectedHour } },
                    modifier = Modifier.fillMaxWidth().height(72.dp),
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    listOf("0", "6", "12", "18", "24").forEach { ChartLabel(it) }
                }
            } else {
                AppText(
                    text = stringResource(R.string.steps_no_hourly),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            var selectedDay by remember(model.week) { mutableStateOf<Int?>(null) }
            val dayFormat = remember { DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault()) }
            ChartHeader(
                title = stringResource(R.string.steps_last_7_days),
                value = selectedDay?.let { i ->
                    val (date, value) = model.week[i]
                    stringResource(R.string.steps_day_value, dayFormat.format(date), value?.let(numbers::format) ?: "–")
                } ?: model.goal?.takeIf { it > 0 }?.let { stringResource(R.string.steps_goal_line, numbers.format(it)) },
            )
            BarChart(
                values = model.week.map { it.second },
                goalLine = model.goal,
                selected = selectedDay,
                onSelect = { selectedDay = it.takeIf { i -> i != selectedDay } },
                modifier = Modifier.fillMaxWidth().height(96.dp),
            )
            Row(modifier = Modifier.fillMaxWidth()) {
                model.week.forEach { (date, _) ->
                    ChartLabel(
                        date.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.getDefault()),
                        Modifier.weight(1f),
                    )
                }
            }

            model.lastReadAtMs?.let { ms ->
                val time = remember(ms) {
                    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
                        .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
                }
                AppText(
                    text = stringResource(R.string.steps_last_read, time),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The watch's step settings. Only fields the user changed are sent, and only when they differ
 * from what the watch has.
 */
@Composable
private fun StepSettingsDialog(
    reminder: Boolean?,
    goal: Int?,
    onDismiss: () -> Unit,
    onSave: (reminder: Boolean?, goal: Int?) -> Unit,
) {
    // null = untouched: the field follows what the watch has, even if a read lands while open.
    var reminderEdit by remember { mutableStateOf<Boolean?>(null) }
    var goalEdit by remember { mutableStateOf<String?>(null) }
    val reminderOn = reminderEdit ?: reminder ?: false
    val goalText = goalEdit ?: goal?.toString() ?: ""
    val goalValue = goalEdit?.toIntOrNull()
    val goalValid = goalEdit == null || goalValue != null && goalValue in GOAL_RANGE
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { AppText(stringResource(R.string.steps_settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                // The whole row is the switch, so TalkBack reads the label with its state.
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.toggleable(
                        value = reminderOn,
                        role = Role.Switch,
                        onValueChange = { reminderEdit = it },
                    ),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        AppText(stringResource(R.string.steps_reminder), style = MaterialTheme.typography.bodyLarge)
                        AppText(
                            stringResource(R.string.steps_reminder_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = reminderOn,
                        onCheckedChange = null,
                    )
                }
                OutlinedTextField(
                    value = goalText,
                    // Rejects other input instead of reshaping it into a different number.
                    onValueChange = { text -> if (text.length <= 6 && text.all(Char::isDigit)) goalEdit = text },
                    label = { AppText(stringResource(R.string.steps_goal_label)) },
                    supportingText = { AppText(stringResource(R.string.steps_goal_range)) },
                    isError = !goalValid,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    trailingIcon = {
                        Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(20.dp))
                    },
                    // The dark theme's outline is close to the dialog colour; without focus the
                    // field would not look editable.
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        unfocusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = goalValid,
                onClick = {
                    val newReminder = reminderEdit?.takeIf { it != reminder }
                    val newGoal = goalValue?.takeIf { it != goal }
                    onSave(newReminder, newGoal)
                },
            ) { AppText(stringResource(R.string.steps_settings_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { AppText(stringResource(android.R.string.cancel)) }
        },
    )
}

/** The watch's own setting range (operation guide 3565); it also takes values between steps. */
private val GOAL_RANGE = 1_000..50_000

@Composable
private fun ChartLabel(text: String, modifier: Modifier = Modifier) {
    AppText(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

/** Section label with the tapped bar's value (or other context) on the right. */
@Composable
private fun ChartHeader(title: String, value: String?) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
        AppText(text = title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
        if (value != null) {
            AppText(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/**
 * Plain bar chart; `null` values (no data) leave a gap, the optional goal is a dashed line.
 * Tapping a bar selects it (the caller shows its value); the other bars dim.
 */
@Composable
private fun BarChart(
    values: List<Int?>,
    goalLine: Int?,
    selected: Int?,
    onSelect: (Int) -> Unit,
    modifier: Modifier,
) {
    val barColor = MaterialTheme.colorScheme.primary
    val dimColor = barColor.copy(alpha = 0.45f)
    // Drawn over the bars too, so it needs contrast against both the card and the bar colour.
    val goalColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
    val baseColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val count = values.size
    val currentOnSelect by rememberUpdatedState(onSelect)
    Canvas(
        modifier = modifier.pointerInput(count) {
            detectTapGestures { offset ->
                if (count > 0) currentOnSelect((offset.x / (size.width.toFloat() / count)).toInt().coerceIn(0, count - 1))
            }
        },
    ) {
        if (values.isEmpty()) return@Canvas
        val max = maxOf(values.maxOf { it ?: 0 }, goalLine ?: 0, 1).toFloat()
        val slot = size.width / values.size
        val barWidth = slot * 0.7f
        values.forEachIndexed { i, value ->
            val left = i * slot + (slot - barWidth) / 2
            drawRoundRect(
                color = baseColor,
                topLeft = Offset(left, size.height - 2f),
                size = Size(barWidth, 2f),
            )
            if (value != null && value > 0) {
                val h = size.height * value / max
                drawRoundRect(
                    color = if (selected == null || selected == i) barColor else dimColor,
                    topLeft = Offset(left, size.height - h),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(barWidth / 4, barWidth / 4),
                )
            }
        }
        goalLine?.takeIf { it > 0 }?.let { goal ->
            val y = size.height - size.height * goal / max
            drawLine(
                color = goalColor,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1.5.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
            )
        }
    }
}
