package org.nacre.clock

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

private const val DAY_MILLIS = 86_400_000L
private val REMINDER_CHOICES = listOf(0, 5, 10, 15, 30, 60, 120, 1440, 2880, 10080)

private enum class Scope(
    val label: String,
) {
    This("Only this event"),
    Future("This and following events"),
    All("All events"),
}

private enum class Pick { StartDate, StartTime, EndDate, EndTime }

@Composable
fun EventEditor(
    original: Event,
    occurrenceDate: LocalDate?,
    onDismiss: () -> Unit,
) {
    val shift =
        occurrenceDate?.let { ChronoUnit.DAYS.between(original.start.toLocalDate(), it) }
            ?: 0
    var event by remember {
        mutableStateOf(
            original.copy(
                start = original.start.plusDays(shift),
                end = original.end.plusDays(shift),
            ),
        )
    }
    var pick by remember { mutableStateOf<Pick?>(null) }
    var repeating by remember { mutableStateOf(false) }
    var addingReminder by remember { mutableStateOf(false) }
    var scopeFor by remember { mutableStateOf<((Scope) -> Unit)?>(null) }
    val existing = original.id > 0
    val series = existing && original.repeat != null && occurrenceDate != null

    val save = {
        val edited = event.copy(end = maxOf(event.end, event.start))
        if (series) {
            scopeFor =
                { scope ->
                    saveScoped(original, occurrenceDate!!, edited, scope, shift)
                    onDismiss()
                }
        } else {
            Events.save(edited)
            onDismiss()
        }
    }
    val delete = {
        if (series) {
            scopeFor =
                { scope ->
                    deleteScoped(original, occurrenceDate!!, scope)
                    onDismiss()
                }
        } else {
            Events.delete(original)
            onDismiss()
        }
    }

    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onDismiss,
                    ) { Icon(painterResource(R.drawable.ic_close), "Close") }
                    Text(
                        if (existing) "Edit event" else "New event",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    if (existing) {
                        IconButton(
                            onClick = delete,
                        ) { Icon(painterResource(R.drawable.ic_delete), "Delete") }
                    }
                    TextButton(onClick = save) { Text("Save") }
                }
                Field("Title", event.title) { event = event.copy(title = it) }
                Setting("Task", { event = event.copy(task = !event.task) }) {
                    Switch(event.task, { event = event.copy(task = it) })
                }
                Setting("All day", { event = toggleAllDay(event) }) {
                    Switch(event.allDay, { event = toggleAllDay(event) })
                }
                DateTimeRow("Starts", event.start, event.allDay, {
                    pick = Pick.StartDate
                }, {
                    pick =
                        Pick.StartTime
                })
                val shownEnd = if (event.allDay) event.end.minusDays(1) else event.end
                DateTimeRow("Ends", maxOf(shownEnd, event.start), event.allDay, {
                    pick =
                        Pick.EndDate
                }, { pick = Pick.EndTime })
                if (!event.allDay) {
                    Text(
                        "Time zone: ${event.zone}",
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                Setting("Repeat", { repeating = true }) {
                    Text(repeatSummary(event), color = MaterialTheme.colorScheme.outline)
                }
                Reminders(event.reminders, { event = event.copy(reminders = it) }) {
                    addingReminder =
                        true
                }
                Field("Location", event.location) { event = event.copy(location = it) }
                Field("Description", event.description, singleLine = false) {
                    event =
                        event.copy(description = it)
                }
                Field("Category", event.category) { event = event.copy(category = it) }
                ColorPicker(event.color) { event = event.copy(color = it) }
                Setting("Show as busy", { event = event.copy(busy = !event.busy) }) {
                    Switch(event.busy, { event = event.copy(busy = it) })
                }
                if (existing) {
                    TextButton(onClick = {
                        Events.save(
                            event.copy(
                                id = 0,
                                uid = Event(start = event.start).uid,
                                exceptions = emptySet(),
                                done = emptySet(),
                            ),
                        )
                        onDismiss()
                    }) { Text("Duplicate") }
                }
            }
        }
    }

    pick?.let { target -> Picker(target, event, { pick = null }) { event = it } }
    if (repeating) {
        RepeatDialog(event, { repeating = false }) {
            event =
                event.copy(repeat = it)
        }
    }
    if (addingReminder) {
        ReminderDialog({ addingReminder = false }) {
            event =
                event.copy(reminders = (event.reminders + it).distinct().sorted().take(5))
        }
    }
    scopeFor?.let { ScopeDialog({ scopeFor = null }, it) }
}

private fun toggleAllDay(event: Event): Event {
    if (event.allDay) {
        val start = event.start.toLocalDate().atTime(9, 0)
        return event.copy(allDay = false, start = start, end = start.plusHours(1))
    }
    val start = event.start.toLocalDate().atStartOfDay()
    val end = maxOf(event.end.toLocalDate().atStartOfDay(), start).plusDays(1)
    return event.copy(allDay = true, start = start, end = end)
}

private fun saveScoped(
    original: Event,
    date: LocalDate,
    edited: Event,
    scope: Scope,
    shift: Long,
) {
    when (scope) {
        Scope.This -> {
            Events.saveAll(
                listOf(
                    original.copy(exceptions = original.exceptions + date),
                    edited.copy(
                        id = 0,
                        uid = "${original.uid}-$date",
                        repeat = null,
                        exceptions = emptySet(),
                    ),
                ),
            )
        }

        Scope.Future -> {
            Events.saveAll(
                listOf(
                    endBefore(original, date),
                    edited.copy(
                        id = 0,
                        uid = Event(start = edited.start).uid,
                        repeat = edited.repeat?.copy(count = 0),
                    ),
                ),
            )
        }

        Scope.All -> {
            Events.save(
                edited.copy(
                    start = edited.start.minusDays(shift),
                    end = edited.end.minusDays(shift),
                ),
            )
        }
    }
}

private fun deleteScoped(
    original: Event,
    date: LocalDate,
    scope: Scope,
) {
    when (scope) {
        Scope.This -> Events.save(original.copy(exceptions = original.exceptions + date))
        Scope.Future -> Events.save(endBefore(original, date))
        Scope.All -> Events.delete(original)
    }
}

private fun endBefore(
    event: Event,
    date: LocalDate,
) = event.copy(repeat = event.repeat?.copy(until = date.minusDays(1), count = 0))

@Composable
private fun Field(
    label: String,
    value: String,
    singleLine: Boolean = true,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.take(10_000)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 3,
    )
}

@Composable
private fun DateTimeRow(
    label: String,
    time: LocalDateTime,
    allDay: Boolean,
    onDate: () -> Unit,
    onTime: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        TextButton(onClick = onDate) { Text(time.format(dateFormatter("EEEdMMMy"))) }
        if (!allDay) TextButton(onClick = onTime) { Text(time.format(timeFormatter())) }
    }
}

@Composable
private fun Picker(
    target: Pick,
    event: Event,
    onDismiss: () -> Unit,
    onChange: (Event) -> Unit,
) {
    val length = event.duration
    when (target) {
        Pick.StartDate -> {
            DateDialog(event.start.toLocalDate(), onDismiss) {
                val start = it.atTime(event.start.toLocalTime())
                onChange(event.copy(start = start, end = start.plus(length)))
            }
        }

        Pick.EndDate -> {
            DateDialog(
                event.end.toLocalDate().let {
                    if (event.allDay) it.minusDays(1) else it
                },
                onDismiss,
            ) {
                val end =
                    if (event.allDay) {
                        it
                            .plusDays(
                                1,
                            ).atStartOfDay()
                    } else {
                        it.atTime(event.end.toLocalTime())
                    }
                onChange(event.copy(end = maxOf(end, event.start)))
            }
        }

        Pick.StartTime -> {
            TimeDialog(event.start.hour, event.start.minute, onDismiss) { hour, minute ->
                val start = event.start.with(LocalTime.of(hour, minute))
                onChange(event.copy(start = start, end = start.plus(length)))
            }
        }

        Pick.EndTime -> {
            TimeDialog(event.end.hour, event.end.minute, onDismiss) { hour, minute ->
                onChange(
                    event.copy(
                        end =
                            maxOf(
                                event.end.with(LocalTime.of(hour, minute)),
                                event.start,
                            ),
                    ),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DateDialog(
    date: LocalDate,
    onDismiss: () -> Unit,
    onConfirm: (LocalDate) -> Unit,
) {
    val state = rememberDatePickerState(date.toEpochDay() * DAY_MILLIS)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            TextButton(onClick = {
                state.selectedDateMillis?.let {
                    onConfirm(
                        LocalDate.ofEpochDay(it / DAY_MILLIS),
                    )
                }
                onDismiss()
            }) { Text("OK") }
        },
    ) { DatePicker(state) }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun Reminders(
    reminders: List<Int>,
    onChange: (List<Int>) -> Unit,
    onAdd: () -> Unit,
) {
    Column {
        Setting(
            "Reminders",
            onAdd,
        ) { Icon(painterResource(R.drawable.ic_add), "Add reminder") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            reminders.forEach { minutes ->
                InputChip(
                    selected = false,
                    onClick = { onChange(reminders - minutes) },
                    label = { Text(reminderText(minutes)) },
                    trailingIcon = {
                        Icon(
                            painterResource(R.drawable.ic_close),
                            "Remove",
                            Modifier.size(16.dp),
                        )
                    },
                )
            }
        }
    }
}

private fun reminderText(minutes: Int) =
    when {
        minutes == 0 -> "At start"
        minutes % 10080 == 0 -> "${minutes / 10080} week before"
        minutes % 1440 == 0 -> "${minutes / 1440} day before"
        else -> formatSpan(minutes.toLong()) + " before"
    }

@Composable
private fun ReminderDialog(
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit,
) {
    var custom by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add reminder") },
        confirmButton = {
            TextButton(onClick = {
                custom.toIntOrNull()?.takeIf { it in 0..MAX_REMINDER_MINUTES }?.let(
                    onPick,
                )
                onDismiss()
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        text = {
            Column {
                REMINDER_CHOICES.forEach { minutes ->
                    Text(
                        reminderText(minutes),
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                onPick(minutes)
                                onDismiss()
                            }.padding(vertical = 10.dp),
                    )
                }
                OutlinedTextField(
                    value = custom,
                    onValueChange = { custom = it.filter(Char::isDigit).take(5) },
                    label = { Text("Minutes before") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        },
    )
}

@Composable
private fun ColorPicker(
    selected: Int,
    onPick: (Int) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        (EVENT_COLORS + selected).distinct().forEach { color ->
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color(color))
                    .border(
                        3.dp,
                        if (color ==
                            selected
                        ) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            Color.Transparent
                        },
                        CircleShape,
                    ).clickable { onPick(color) },
            )
        }
    }
}

@Composable
private fun ScopeDialog(
    onDismiss: () -> Unit,
    onPick: (Scope) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Repeating event") },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        text = {
            Column {
                Scope.entries.forEach { scope ->
                    Text(
                        scope.label,
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                onDismiss()
                                onPick(scope)
                            }.padding(vertical = 12.dp),
                    )
                }
            }
        },
    )
}

private fun repeatSummary(event: Event): String {
    val repeat = event.repeat ?: return "Does not repeat"
    val unit =
        repeat.frequency.name
            .lowercase()
            .removeSuffix("ly")
            .replace("dai", "day")
    val every =
        if (repeat.interval ==
            1
        ) {
            "Every $unit"
        } else {
            "Every ${repeat.interval} ${unit}s"
        }
    val limit =
        when {
            repeat.until != null -> "until ${repeat.until.format(dateFormatter("dMMMy"))}"
            repeat.count > 0 -> "${repeat.count} times"
            else -> null
        }
    return listOfNotNull(every, limit).joinToString(", ")
}

private fun monthlyLabel(
    by: MonthlyBy,
    date: LocalDate,
): String {
    val weekday = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
    return when (by) {
        MonthlyBy.DAY -> "On day ${date.dayOfMonth}"
        MonthlyBy.WEEKDAY -> "On the ${ordinal(weekOfMonth(date))} $weekday"
        MonthlyBy.LAST_DAY -> "On the last day"
        MonthlyBy.LAST_WEEKDAY -> "On the last $weekday"
    }
}

private fun ordinal(number: Int) =
    listOf("first", "second", "third", "fourth", "fifth")[
        number -
            1,
    ]

@Composable
private fun RepeatDialog(
    event: Event,
    onDismiss: () -> Unit,
    onConfirm: (Repeat?) -> Unit,
) {
    val start = event.start.toLocalDate()
    var frequency by remember { mutableStateOf(event.repeat?.frequency) }
    var interval by remember { mutableStateOf((event.repeat?.interval ?: 1).toString()) }
    var days by remember { mutableStateOf(event.repeat?.days ?: setOf(start.dayOfWeek)) }
    var monthlyBy by remember { mutableStateOf(event.repeat?.monthlyBy ?: MonthlyBy.DAY) }
    var until by remember { mutableStateOf(event.repeat?.until) }
    var count by remember {
        mutableStateOf(
            event.repeat
                ?.count
                ?.takeIf { it > 0 }
                ?.toString()
                .orEmpty(),
        )
    }
    var pickingUntil by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Repeat") },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(
                    frequency?.let {
                        Repeat(
                            frequency = it,
                            interval = interval.toIntOrNull()?.coerceIn(1, 1000) ?: 1,
                            days = if (it == Frequency.WEEKLY) days else emptySet(),
                            monthlyBy = monthlyBy,
                            until = until,
                            count =
                                if (until ==
                                    null
                                ) {
                                    count.toIntOrNull()?.coerceIn(0, 100_000) ?: 0
                                } else {
                                    0
                                },
                        )
                    },
                )
                onDismiss()
            }) { Text("OK") }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Choice("Does not repeat", frequency == null) { frequency = null }
                Frequency.entries.forEach { option ->
                    Choice(
                        option.name.lowercase().replaceFirstChar(Char::uppercase),
                        frequency == option,
                    ) {
                        frequency = option
                    }
                }
                if (frequency == null) return@Column
                OutlinedTextField(
                    value = interval,
                    onValueChange = { interval = it.filter(Char::isDigit).take(4) },
                    label = { Text("Every") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
                if (frequency ==
                    Frequency.WEEKLY
                ) {
                    DayPicker(days) {
                        days =
                            it.ifEmpty { setOf(start.dayOfWeek) }
                    }
                }
                if (frequency == Frequency.MONTHLY || frequency == Frequency.YEARLY) {
                    MonthlyBy.entries.forEach {
                        Choice(
                            monthlyLabel(it, start),
                            monthlyBy == it,
                        ) { monthlyBy = it }
                    }
                }
                Choice("Forever", until == null && count.isBlank()) {
                    until = null
                    count =
                        ""
                }
                Choice(
                    "Until ${until?.format(dateFormatter("dMMMy")) ?: "…"}",
                    until != null,
                ) { pickingUntil = true }
                OutlinedTextField(
                    value = count,
                    onValueChange = {
                        count = it.filter(Char::isDigit).take(5)
                        until =
                            null
                    },
                    label = { Text("Number of times") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        },
    )

    if (pickingUntil) {
        DateDialog(until ?: start.plusMonths(1), { pickingUntil = false }) {
            until = maxOf(it, start)
            count = ""
        }
    }
}

@Composable
private fun Choice(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick)
        Text(label)
    }
}
