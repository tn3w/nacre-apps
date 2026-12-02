package org.nacre.clock

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

private val HOUR_HEIGHT = 56.dp

enum class CalendarView { Month, Week, Day, Year, List }

data class Editing(
    val event: Event,
    val date: LocalDate?,
)

@Composable
fun CalendarScreen() {
    val ready by Events.ready.collectAsState()
    if (!ready) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "Unlock your device to see your calendar",
                color = MaterialTheme.colorScheme.outline,
            )
        }
        return
    }
    val events by Events.list.collectAsState()
    val hidden by Events.hidden.collectAsState()
    var view by rememberSaveable { mutableStateOf(CalendarView.Month) }
    var selected by rememberSaveable { mutableStateOf(LocalDate.now()) }
    var editing by remember { mutableStateOf<Editing?>(null) }
    val open = { occurrence: Occurrence ->
        editing =
            Editing(occurrence.event, occurrence.date)
    }

    Box(Modifier.fillMaxSize()) {
        Column {
            Header(view, selected, { view = it }, { selected = it })
            when (view) {
                CalendarView.Month -> {
                    MonthView(selected, events, hidden, open) {
                        selected =
                            it
                    }
                }

                CalendarView.Week -> {
                    TimeGrid(week(selected), events, hidden, open)
                }

                CalendarView.Day -> {
                    TimeGrid(listOf(selected), events, hidden, open)
                }

                CalendarView.Year -> {
                    YearView(selected.year) {
                        selected = it
                        view = CalendarView.Month
                    }
                }

                CalendarView.List -> {
                    AgendaList(selected, events, hidden, open)
                }
            }
        }
        FloatingActionButton(
            onClick = { editing = Editing(newEvent(selected), null) },
            modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp),
        ) {
            Icon(painterResource(R.drawable.ic_add), "Add event")
        }
    }

    editing?.let { EventEditor(it.event, it.date) { editing = null } }
    ImportDialog()
}

private fun newEvent(date: LocalDate): Event {
    val hour = (LocalTime.now().hour + 1).coerceAtMost(23)
    val start = date.atTime(hour, 0)
    return Event(start = start, end = start.plusHours(1))
}

private fun week(date: LocalDate): List<LocalDate> {
    val first = date.with(TemporalAdjusters.previousOrSame(firstDayOfWeek()))
    return List(7) { first.plusDays(it.toLong()) }
}

fun firstDayOfWeek() = WeekFields.of(Locale.getDefault()).firstDayOfWeek

@Composable
private fun Header(
    view: CalendarView,
    selected: LocalDate,
    onView: (CalendarView) -> Unit,
    onSelect: (LocalDate) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var filtering by remember { mutableStateOf(false) }
    val title =
        when (view) {
            CalendarView.Year -> selected.year.toString()
            CalendarView.Day -> selected.format(dateFormatter("EEEdMMMy"))
            else -> selected.format(dateFormatter("MMMMy"))
        }
    val step = { forward: Long ->
        onSelect(
            when (view) {
                CalendarView.Month, CalendarView.List -> selected.plusMonths(forward)
                CalendarView.Week -> selected.plusWeeks(forward)
                CalendarView.Day -> selected.plusDays(forward)
                CalendarView.Year -> selected.plusYears(forward)
            },
        )
    }

    Column(Modifier.padding(16.dp, 16.dp, 8.dp, 0.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                Modifier
                    .weight(
                        1f,
                    ).padding(start = 4.dp)
                    .clickable { onSelect(LocalDate.now()) },
                style = MaterialTheme.typography.headlineSmall,
                maxLines = 1,
            )
            IconButton(onClick = {
                step(-1)
            }) { Icon(painterResource(R.drawable.ic_left), "Previous") }
            IconButton(
                onClick = { step(1) },
            ) { Icon(painterResource(R.drawable.ic_right), "Next") }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(painterResource(R.drawable.ic_more), "More")
                }
                CalendarMenu(menu, { menu = false }, { filtering = true })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CalendarView.entries.forEach {
                FilterChip(view == it, { onView(it) }, { Text(it.name) })
            }
        }
    }

    if (filtering) CategoryFilter { filtering = false }
}

@Composable
private fun CalendarMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onFilter: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val importer =
        rememberLauncherForActivityResult(OpenDocument()) { uri ->
            Events.pendingImport.value = uri
        }
    val exporter =
        rememberLauncherForActivityResult(CreateDocument("text/calendar")) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            scope.launch {
                val result =
                    withContext(Dispatchers.IO) { runCatching { Events.export(uri) } }
                val message = if (result.isSuccess) "Exported" else "Export failed"
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        }

    DropdownMenu(expanded, onDismiss) {
        DropdownMenuItem({ Text("Import .ics (Fossify, others)") }, {
            onDismiss()
            importer.launch(
                arrayOf("text/calendar", "text/plain", "application/octet-stream"),
            )
        })
        DropdownMenuItem({ Text("Export .ics") }, {
            onDismiss()
            exporter.launch("calendar.ics")
        })
        DropdownMenuItem({ Text("Filter categories") }, {
            onDismiss()
            onFilter()
        })
    }
}

@Composable
private fun CategoryFilter(onDismiss: () -> Unit) {
    val events by Events.list.collectAsState()
    val hidden by Events.hidden.collectAsState()
    val categories = remember(events) { events.map(Event::category).distinct().sorted() }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
        title = { Text("Show categories") },
        text = {
            LazyColumn {
                items(categories) { category ->
                    val visible = category !in hidden
                    val toggle = {
                        Events.setHidden(
                            if (visible) {
                                hidden + category
                            } else {
                                hidden -
                                    category
                            },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().clickable(onClick = toggle),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(visible, { toggle() })
                        Text(category.ifBlank { "No category" })
                    }
                }
            }
        },
    )
}

@Composable
private fun ImportDialog() {
    val context = LocalContext.current
    val uri by Events.pendingImport.collectAsState()
    var parsed by remember(uri) { mutableStateOf<Result<List<Event>>?>(null) }
    val target = uri ?: return
    val dismiss = { Events.pendingImport.value = null }

    LaunchedEffect(target) {
        parsed = withContext(Dispatchers.IO) { runCatching { Events.readImport(target) } }
    }
    val result = parsed ?: return
    val events = result.getOrDefault(emptyList())
    val message =
        when {
            result.isFailure -> "This file could not be read."
            events.isEmpty() -> "No events found in this file."
            else -> "Import ${events.size} events? Events already imported are updated."
        }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Import calendar") },
        text = { Text(message) },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
        confirmButton = {
            TextButton(
                enabled = events.isNotEmpty(),
                onClick = {
                    val count = Events.import(events)
                    Toast
                        .makeText(
                            context,
                            "Imported $count events",
                            Toast.LENGTH_SHORT,
                        ).show()
                    dismiss()
                },
            ) { Text("Import") }
        },
    )
}

@Composable
private fun MonthView(
    selected: LocalDate,
    events: List<Event>,
    hidden: Set<String>,
    onOpen: (Occurrence) -> Unit,
    onSelect: (LocalDate) -> Unit,
) {
    val month = YearMonth.from(selected)
    val first = month.atDay(1).with(TemporalAdjusters.previousOrSame(firstDayOfWeek()))
    val days = List(42) { first.plusDays(it.toLong()) }
    val occurrences =
        remember(
            month,
            events,
            hidden,
        ) { Events.occurrences(days.first(), days.last(), events) }
    val today = LocalDate.now()
    val colors = MaterialTheme.colorScheme

    Column(Modifier.padding(8.dp)) {
        Row {
            days.take(7).forEach {
                Text(
                    it.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.getDefault()),
                    Modifier.weight(1f),
                    color = colors.outline,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
        days.chunked(7).forEach { row ->
            Row {
                row.forEach { day ->
                    val dots = occurrences.filter { it.covers(day) }.take(3)
                    val background =
                        when (day) {
                            selected -> colors.primaryContainer
                            else -> Color.Transparent
                        }
                    Column(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(MaterialTheme.shapes.small)
                            .background(background)
                            .clickable { onSelect(day) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            day.dayOfMonth.toString(),
                            color =
                                when {
                                    day == today -> colors.primary
                                    YearMonth.from(day) != month -> colors.outline
                                    else -> colors.onSurface
                                },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            dots.forEach {
                                Box(
                                    Modifier
                                        .size(
                                            5.dp,
                                        ).clip(CircleShape)
                                        .background(Color(it.event.color)),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    val agenda = occurrences.filter { it.covers(selected) }
    LazyColumn(contentPadding = PaddingValues(16.dp, 8.dp, 16.dp, 96.dp)) {
        if (agenda.isEmpty()) item { Text("No events", color = colors.outline) }
        items(agenda, key = { "${it.event.id}/${it.date}" }) { EventRow(it, onOpen) }
    }
}

@Composable
private fun EventRow(
    occurrence: Occurrence,
    onOpen: (Occurrence) -> Unit,
) {
    val event = occurrence.event
    val formatter = timeFormatter()
    val time =
        if (event.allDay) {
            "All day"
        } else {
            listOf(
                occurrence.start,
                occurrence.end,
            ).joinToString(" – ") { it.format(formatter) }
        }
    Row(
        Modifier.fillMaxWidth().clickable { onOpen(occurrence) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(
                    4.dp,
                ).height(40.dp)
                .clip(CircleShape)
                .background(Color(event.color)),
        )
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                event.title.ifBlank { "Untitled" },
                style = MaterialTheme.typography.bodyLarge,
                textDecoration = TextDecoration.LineThrough.takeIf { occurrence.done },
            )
            Text(
                listOf(
                    time,
                    event.location,
                ).filter(String::isNotBlank).joinToString(" · "),
                color = MaterialTheme.colorScheme.outline,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (event.task) Checkbox(occurrence.done, { Events.toggleDone(occurrence) })
    }
}

@Composable
private fun TimeGrid(
    days: List<LocalDate>,
    events: List<Event>,
    hidden: Set<String>,
    onOpen: (Occurrence) -> Unit,
) {
    val occurrences =
        remember(
            days,
            events,
            hidden,
        ) { Events.occurrences(days.first(), days.last(), events) }
    val colors = MaterialTheme.colorScheme

    Row(Modifier.padding(start = 40.dp, end = 8.dp)) {
        days.forEach { day ->
            Column(
                Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    day.format(dateFormatter("EEEd")),
                    fontSize = 12.sp,
                    color =
                        if (day ==
                            LocalDate.now()
                        ) {
                            colors.primary
                        } else {
                            colors.outline
                        },
                )
                occurrences.filter { it.event.allDay && it.covers(day) }.forEach {
                    Chip(it, onOpen, Modifier.fillMaxWidth().height(20.dp))
                }
            }
        }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(Unit) { scroll.scrollTo(scroll.maxValue * 7 / 24) }
    Row(Modifier.verticalScroll(scroll).padding(end = 8.dp, bottom = 96.dp)) {
        Column(Modifier.width(40.dp)) {
            repeat(24) {
                Text(
                    LocalTime.of(it, 0).format(dateFormatter("j")),
                    Modifier.height(HOUR_HEIGHT),
                    fontSize = 10.sp,
                    color = colors.outline,
                )
            }
        }
        days.forEach { day ->
            val timed = occurrences.filter { !it.event.allDay && it.covers(day) }
            BoxWithConstraints(Modifier.weight(1f).height(HOUR_HEIGHT * 24)) {
                repeat(24) {
                    Box(
                        Modifier
                            .offset(y = HOUR_HEIGHT * it)
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(colors.outlineVariant),
                    )
                }
                columns(timed, day).forEach { (occurrence, column, count) ->
                    val start = minutesOn(occurrence.start.toLocalDateTime(), day)
                    val end =
                        maxOf(
                            minutesOn(occurrence.end.toLocalDateTime(), day),
                            start + 20,
                        )
                    Chip(
                        occurrence,
                        onOpen,
                        Modifier
                            .offset(
                                x = maxWidth * column / count,
                                y =
                                    HOUR_HEIGHT * start / 60,
                            ).width(maxWidth / count)
                            .height(HOUR_HEIGHT * (end - start) / 60),
                    )
                }
            }
        }
    }
}

private fun minutesOn(
    time: LocalDateTime,
    day: LocalDate,
) = when {
    time.toLocalDate() < day -> 0
    time.toLocalDate() > day -> 24 * 60
    else -> time.hour * 60 + time.minute
}

private fun columns(
    occurrences: List<Occurrence>,
    day: LocalDate,
): List<Triple<Occurrence, Int, Int>> {
    val ends = mutableListOf<Int>()
    val placed =
        occurrences.sortedBy { minutesOn(it.start.toLocalDateTime(), day) }.map {
            occurrence ->
            val start = minutesOn(occurrence.start.toLocalDateTime(), day)
            val column =
                ends.indexOfFirst { it <= start }.takeIf { it >= 0 }
                    ?: ends.size.also { ends.add(0) }
            ends[column] =
                maxOf(minutesOn(occurrence.end.toLocalDateTime(), day), start + 20)
            occurrence to column
        }
    return placed.map { Triple(it.first, it.second, ends.size) }
}

@Composable
private fun Chip(
    occurrence: Occurrence,
    onOpen: (Occurrence) -> Unit,
    modifier: Modifier,
) {
    Box(
        modifier
            .padding(1.dp)
            .clip(MaterialTheme.shapes.extraSmall)
            .background(Color(occurrence.event.color))
            .clickable { onOpen(occurrence) }
            .padding(horizontal = 3.dp),
    ) {
        Text(
            occurrence.event.title.ifBlank { "Untitled" },
            color = Color.White,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textDecoration = if (occurrence.done) TextDecoration.LineThrough else null,
        )
    }
}

@Composable
private fun YearView(
    year: Int,
    onSelect: (LocalDate) -> Unit,
) {
    val today = LocalDate.now()
    LazyVerticalGrid(
        GridCells.Fixed(3),
        contentPadding = PaddingValues(8.dp, 8.dp, 8.dp, 96.dp),
    ) {
        items(12) { index ->
            val month = YearMonth.of(year, index + 1)
            val first =
                month
                    .atDay(
                        1,
                    ).with(TemporalAdjusters.previousOrSame(firstDayOfWeek()))
            Column(Modifier.padding(6.dp).clickable { onSelect(month.atDay(1)) }) {
                Text(
                    month.month.getDisplayName(TextStyle.FULL, Locale.getDefault()),
                    color = MaterialTheme.colorScheme.primary,
                )
                List(42) { first.plusDays(it.toLong()) }.chunked(7).forEach { row ->
                    Row {
                        row.forEach { day ->
                            Text(
                                if (YearMonth.from(day) ==
                                    month
                                ) {
                                    day.dayOfMonth.toString()
                                } else {
                                    ""
                                },
                                Modifier.weight(1f).aspectRatio(1f),
                                fontSize = 8.sp,
                                color =
                                    if (day ==
                                        today
                                    ) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgendaList(
    selected: LocalDate,
    events: List<Event>,
    hidden: Set<String>,
    onOpen: (Occurrence) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val searching = query.isNotBlank()
    val occurrences =
        remember(selected, events, hidden, query) {
            val matching = events.filter { it.matches(query.trim()) }
            val from = if (searching) selected.minusYears(5) else selected
            Events
                .occurrences(from, selected.plusYears(if (searching) 5 else 1), matching)
                .take(500)
        }

    Column {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(16.dp, 8.dp),
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
            placeholder = { Text("Search events") },
            singleLine = true,
        )
        LazyColumn(
            Modifier.fillMaxHeight(),
            contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 96.dp),
        ) {
            if (occurrences.isEmpty()) {
                item {
                    Text("No events", color = MaterialTheme.colorScheme.outline)
                }
            }
            occurrences.groupBy(Occurrence::firstDay).forEach { (day, list) ->
                item(key = day.toString()) {
                    Text(
                        day.format(dateFormatter("EEEEdMMMMy")),
                        Modifier.padding(top = 12.dp),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                items(
                    list,
                    key = { "${it.event.id}/${it.date}" },
                ) { EventRow(it, onOpen) }
            }
        }
    }
}
