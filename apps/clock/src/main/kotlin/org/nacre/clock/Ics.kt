package org.nacre.clock

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

const val MAX_ICS_BYTES = 4 * 1024 * 1024
private const val MAX_EVENTS = 5_000
private const val MAX_TEXT = 10_000
private val ESCAPED = Regex("\\\\(.)")
private val FOLD = Regex("\n[ \t]")
private val WEEKS = Regex("([+-]?)P(\\d{1,4})W")
private val WEEKDAYS = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
private val DATE = DateTimeFormatter.ofPattern("yyyyMMdd")
private val DATE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
private val YEARS = 1900..2999

private data class Line(
    val name: String,
    val parameters: Map<String, String>,
    val value: String,
) {
    val text get() =
        value
            .replace(ESCAPED) {
                when (val character = it.groupValues[1]) {
                    "n", "N" -> "\n"
                    else -> character
                }
            }.take(MAX_TEXT)
}

private data class Time(
    val value: LocalDateTime,
    val allDay: Boolean,
    val zone: ZoneId,
)

private class Component(
    val task: Boolean,
) {
    val lines = mutableListOf<Line>()
    val reminders = mutableListOf<Int>()

    operator fun get(name: String) = lines.find { it.name == name }

    fun all(name: String) = lines.filter { it.name == name }
}

fun parseIcs(text: String): List<Event> {
    val components = components(text)
    val events =
        components.mapNotNull { component ->
            runCatching { event(component) }.getOrNull()?.let { it to component }
        }
    val parents =
        events
            .filter { it.second["RECURRENCE-ID"] == null }
            .associate { it.first.uid to it.first }
            .toMutableMap()

    val moved =
        events.mapNotNull { (event, component) ->
            val line = component["RECURRENCE-ID"] ?: return@mapNotNull null
            val day = time(line)?.value?.toLocalDate() ?: return@mapNotNull null
            event to day
        }
    moved.groupBy({ it.first.uid }, { it.second }).forEach { (uid, days) ->
        parents[uid]?.let { parents[uid] = it.copy(exceptions = it.exceptions + days) }
    }
    val children = moved.map { (event, day) ->
        event.copy(uid = "${event.uid}-$day", repeat = null)
    }
    return parents.values + children
}

private fun components(text: String): List<Component> {
    val unfolded = text.replace("\r\n", "\n").replace('\r', '\n').replace(FOLD, "")
    val components = mutableListOf<Component>()
    var current: Component? = null
    var alarm = false

    unfolded.lineSequence().mapNotNull(::line).forEach { line ->
        val component = line.value.uppercase()
        when {
            line.name == "BEGIN" && component in setOf("VEVENT", "VTODO") -> {
                current = Component(component == "VTODO")
            }

            line.name == "BEGIN" && component == "VALARM" -> {
                alarm = true
            }

            line.name == "END" && component == "VALARM" -> {
                alarm = false
            }

            line.name == "END" && component in setOf("VEVENT", "VTODO") -> {
                current?.takeIf { components.size < MAX_EVENTS }?.let(components::add)
                current = null
            }

            alarm && line.name == "TRIGGER" -> {
                current?.reminders?.let { reminders ->
                    reminder(line)?.let(reminders::add)
                }
            }

            !alarm -> {
                current?.lines?.add(line)
            }
        }
    }
    return components
}

private fun line(raw: String): Line? {
    var quoted = false
    val colon =
        raw.indices.firstOrNull { index ->
            if (raw[index] == '"') quoted = !quoted
            raw[index] == ':' && !quoted
        } ?: return null
    val head = raw.substring(0, colon).split(';')
    val parameters =
        head.drop(1).associate {
            it.substringBefore('=').uppercase() to it.substringAfter('=').trim('"')
        }
    return Line(head.first().uppercase(), parameters, raw.substring(colon + 1))
}

private fun event(component: Component): Event? {
    val startLine = component["DTSTART"] ?: component["DUE"] ?: return null
    val start = time(startLine) ?: return null
    val end = endTime(component, start)
    val zone = start.zone.id
    val day = start.value.toLocalDate()
    val transparent = component["TRANSP"]?.value.equals("TRANSPARENT", ignoreCase = true)
    val completed = component["STATUS"]?.value.equals("COMPLETED", ignoreCase = true)
    val color = component["X-SMT-CATEGORY-COLOR"]?.value?.toIntOrNull()

    return Event(
        uid =
            component["UID"]?.text?.take(255).orEmpty().ifBlank {
                Event(start = start.value).uid
            },
        title = component["SUMMARY"]?.text.orEmpty(),
        start = start.value,
        end = end,
        allDay = start.allDay,
        zone = zone,
        location = component["LOCATION"]?.text.orEmpty(),
        description = component["DESCRIPTION"]?.text.orEmpty(),
        repeat = component["RRULE"]?.let { repeat(it.value) },
        exceptions = component.all("EXDATE").flatMap(::exceptions).toSet(),
        reminders =
            component.reminders
                .distinct()
                .sorted()
                .take(5),
        category =
            component["CATEGORIES"]
                ?.text
                ?.substringBefore(
                    ',',
                )?.take(100)
                .orEmpty(),
        color = color?.or(0xFF shl 24) ?: EVENT_COLORS.first(),
        task = component.task,
        done = if (component.task && completed) setOf(day) else emptySet(),
        busy = !transparent,
    )
}

private fun endTime(
    component: Component,
    start: Time,
): LocalDateTime {
    val explicit =
        (
            component["DTEND"]
                ?: component["DUE"]?.takeIf { component["DTSTART"] != null }
        )?.let(::time)
            ?.let {
                it.value
                    .atZone(
                        it.zone,
                    ).withZoneSameInstant(start.zone)
                    .toLocalDateTime()
            }
    val duration = component["DURATION"]?.value?.let(::duration)?.let(start.value::plus)
    val fallback = if (start.allDay) start.value.plusDays(1) else start.value
    val end = explicit ?: duration ?: fallback
    return if (end < start.value || end.year > 2999) fallback else end
}

private fun time(line: Line): Time? = time(line.value, line.parameters)

private fun time(
    value: String,
    parameters: Map<String, String>,
): Time? =
    runCatching {
        val system = ZoneId.systemDefault()
        val text = value.trim()
        if (parameters["VALUE"] == "DATE" || text.length == 8) {
            val date = LocalDate.parse(text.take(8), DATE)
            return@runCatching Time(date.atStartOfDay(), true, system)
        }
        val local = LocalDateTime.parse(text.take(15), DATE_TIME)
        val zone =
            parameters["TZID"]?.let { id ->
                id.takeIf { it in ZoneId.getAvailableZoneIds() }?.let(ZoneId::of)
            }
        when {
            text.endsWith("Z") -> {
                Time(
                    local
                        .atOffset(
                            ZoneOffset.UTC,
                        ).atZoneSameInstant(system)
                        .toLocalDateTime(),
                    false,
                    system,
                )
            }

            zone != null -> {
                Time(local, false, zone)
            }

            else -> {
                Time(local, false, system)
            }
        }
    }.getOrNull()?.takeIf { it.value.year in YEARS }

private fun exceptions(line: Line): List<LocalDate> =
    line.value.split(',').mapNotNull {
        time(it, line.parameters)?.value?.toLocalDate()
    }

private fun duration(text: String): Duration? {
    WEEKS.matchEntire(text.trim())?.let {
        val weeks = Duration.ofDays(it.groupValues[2].toLong() * 7)
        return if (it.groupValues[1] == "-") weeks.negated() else weeks
    }
    return runCatching { Duration.parse(text.trim()) }.getOrNull()
}

private fun reminder(line: Line): Int? {
    if (line.parameters["VALUE"] == "DATE-TIME") return null
    val minutes = duration(line.value)?.negated()?.toMinutes() ?: return null
    return minutes.takeIf { it in 0..MAX_REMINDER_MINUTES }?.toInt()
}

private fun repeat(value: String): Repeat? {
    val parts =
        value.split(';').associate {
            it.substringBefore('=').uppercase() to it.substringAfter('=').uppercase()
        }
    val frequency = Frequency.entries.find { it.name == parts["FREQ"] } ?: return null
    val byDay = parts["BYDAY"].orEmpty().split(',').filter(String::isNotBlank)
    val days =
        byDay.mapNotNull { code ->
            WEEKDAYS
                .indexOf(
                    code.takeLast(2),
                ).takeIf { it >= 0 }
                ?.let { DayOfWeek.of(it + 1) }
        }
    val ordinal = byDay.firstOrNull()?.dropLast(2)?.toIntOrNull()
    val monthlyBy =
        when {
            parts["BYMONTHDAY"] == "-1" -> MonthlyBy.LAST_DAY
            ordinal == -1 -> MonthlyBy.LAST_WEEKDAY
            ordinal != null -> MonthlyBy.WEEKDAY
            else -> MonthlyBy.DAY
        }
    return Repeat(
        frequency = frequency,
        interval = parts["INTERVAL"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 1,
        days = if (frequency == Frequency.WEEKLY) days.toSet() else emptySet(),
        monthlyBy = monthlyBy,
        until = parts["UNTIL"]?.let { time(it, emptyMap()) }?.value?.toLocalDate(),
        count = parts["COUNT"]?.toIntOrNull()?.coerceIn(0, 100_000) ?: 0,
    )
}

fun writeIcs(events: List<Event>): String {
    val stamp = Instant.now().atOffset(ZoneOffset.UTC).format(DATE_TIME) + "Z"
    val lines =
        listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Nacre//Clock//EN") +
            events.flatMap { eventLines(it, stamp) } +
            "END:VCALENDAR"
    return lines.joinToString("") { fold(it) + "\r\n" }
}

private fun eventLines(
    event: Event,
    stamp: String,
): List<String> {
    val type = if (event.task) "VTODO" else "VEVENT"
    val completed = event.task && event.repeat == null && event.done.isNotEmpty()
    val alarms =
        event.reminders.flatMap {
            listOf(
                "BEGIN:VALARM",
                "ACTION:DISPLAY",
                "DESCRIPTION:Reminder",
                "TRIGGER:-PT${it}M",
                "END:VALARM",
            )
        }
    val end = if (event.task) "DUE" else "DTEND"
    return listOfNotNull(
        "BEGIN:$type",
        "UID:${escape(event.uid)}",
        "DTSTAMP:$stamp",
        "SUMMARY:${escape(event.title)}",
        "DTSTART${timeText(event, event.start)}",
        "$end${timeText(event, event.end)}",
        event.location.ifBlank { null }?.let { "LOCATION:${escape(it)}" },
        event.description.ifBlank { null }?.let { "DESCRIPTION:${escape(it)}" },
        event.category.ifBlank { null }?.let { "CATEGORIES:${escape(it)}" },
        "X-SMT-CATEGORY-COLOR:${event.color}",
        if (event.busy) "TRANSP:OPAQUE" else "TRANSP:TRANSPARENT",
        event.repeat?.let { "RRULE:${rule(it, event.start.toLocalDate())}" },
        "STATUS:COMPLETED".takeIf { completed },
    ) +
        event.exceptions.sorted().map {
            "EXDATE${timeText(event, it.atTime(event.start.toLocalTime()))}"
        } + alarms + "END:$type"
}

private fun timeText(
    event: Event,
    time: LocalDateTime,
) = if (event.allDay) {
    ";VALUE=DATE:${time.format(DATE)}"
} else {
    ";TZID=${event.zone}:${time.format(DATE_TIME)}"
}

private fun rule(
    repeat: Repeat,
    start: LocalDate,
): String {
    val weekday = WEEKDAYS[start.dayOfWeek.ordinal]
    val monthly = repeat.frequency in setOf(Frequency.MONTHLY, Frequency.YEARLY)
    val byMonth =
        "BYMONTH=${start.monthValue}".takeIf {
            repeat.frequency ==
                Frequency.YEARLY
        }
    val byDay =
        when {
            repeat.frequency == Frequency.WEEKLY && repeat.days.isNotEmpty() -> {
                "BYDAY=" + repeat.days.sorted().joinToString(",") { WEEKDAYS[it.ordinal] }
            }

            !monthly -> {
                null
            }

            repeat.monthlyBy == MonthlyBy.WEEKDAY -> {
                "BYDAY=${weekOfMonth(start)}$weekday"
            }

            repeat.monthlyBy == MonthlyBy.LAST_WEEKDAY -> {
                "BYDAY=-1$weekday"
            }

            repeat.monthlyBy == MonthlyBy.LAST_DAY -> {
                "BYMONTHDAY=-1"
            }

            else -> {
                null
            }
        }
    return listOfNotNull(
        "FREQ=${repeat.frequency.name}",
        "INTERVAL=${repeat.interval}",
        byMonth.takeIf { byDay != null },
        byDay,
        repeat.until?.let { "UNTIL=${it.format(DATE)}" },
        repeat.count.takeIf { it > 0 }?.let { "COUNT=$it" },
    ).joinToString(";")
}

private fun escape(text: String) =
    text
        .replace("\\", "\\\\")
        .replace(";", "\\;")
        .replace(",", "\\,")
        .replace("\r\n", "\\n")
        .replace("\n", "\\n")

private fun fold(line: String) = line.chunked(73).joinToString("\r\n ")
