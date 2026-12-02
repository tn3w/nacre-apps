package org.nacre.clock

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.UUID

const val MAX_REMINDER_MINUTES = 4 * 7 * 24 * 60
val EVENT_COLORS =
    listOf(
        0xFF1E88E5,
        0xFF43A047,
        0xFFE53935,
        0xFFFB8C00,
        0xFF8E24AA,
        0xFF00ACC1,
        0xFF6D4C41,
        0xFF757575,
    ).map(Long::toInt)

enum class Frequency { DAILY, WEEKLY, MONTHLY, YEARLY }

enum class MonthlyBy { DAY, WEEKDAY, LAST_DAY, LAST_WEEKDAY }

data class Repeat(
    val frequency: Frequency,
    val interval: Int = 1,
    val days: Set<DayOfWeek> = emptySet(),
    val monthlyBy: MonthlyBy = MonthlyBy.DAY,
    val until: LocalDate? = null,
    val count: Int = 0,
) {
    fun candidates(
        first: LocalDate,
        period: Long,
    ): List<LocalDate> {
        val step = period * interval
        return when (frequency) {
            Frequency.DAILY -> {
                listOf(first.plusDays(step))
            }

            Frequency.WEEKLY -> {
                val monday =
                    first
                        .plusWeeks(step)
                        .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                days
                    .ifEmpty { setOf(first.dayOfWeek) }
                    .sorted()
                    .map { monday.with(TemporalAdjusters.nextOrSame(it)) }
            }

            Frequency.MONTHLY -> {
                listOfNotNull(monthly(YearMonth.from(first).plusMonths(step), first))
            }

            Frequency.YEARLY -> {
                listOfNotNull(monthly(YearMonth.from(first).plusYears(step), first))
            }
        }
    }

    private fun monthly(
        month: YearMonth,
        first: LocalDate,
    ): LocalDate? =
        when (monthlyBy) {
            MonthlyBy.DAY -> {
                first.dayOfMonth.takeIf(month::isValidDay)?.let(month::atDay)
            }

            MonthlyBy.LAST_DAY -> {
                month.atEndOfMonth()
            }

            MonthlyBy.WEEKDAY -> {
                month
                    .atDay(1)
                    .with(
                        TemporalAdjusters.dayOfWeekInMonth(
                            weekOfMonth(first),
                            first.dayOfWeek,
                        ),
                    ).takeIf { YearMonth.from(it) == month }
            }

            MonthlyBy.LAST_WEEKDAY -> {
                month.atDay(1).with(TemporalAdjusters.lastInMonth(first.dayOfWeek))
            }
        }

    fun periodsBefore(
        first: LocalDate,
        from: LocalDate,
    ): Long {
        val unit =
            when (frequency) {
                Frequency.DAILY -> ChronoUnit.DAYS
                Frequency.WEEKLY -> ChronoUnit.WEEKS
                Frequency.MONTHLY -> ChronoUnit.MONTHS
                Frequency.YEARLY -> ChronoUnit.YEARS
            }
        return maxOf(0, unit.between(first, from) / interval - 1)
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("frequency", frequency.name)
            .put("interval", interval)
            .put("days", days.sumOf { 1 shl it.ordinal })
            .put("monthlyBy", monthlyBy.name)
            .put("until", until?.toString())
            .put("count", count)

    companion object {
        fun fromJson(json: JSONObject): Repeat {
            val mask = json.getInt("days")
            return Repeat(
                frequency = Frequency.valueOf(json.getString("frequency")),
                interval = json.getInt("interval").coerceIn(1, 1000),
                days =
                    DayOfWeek.entries
                        .filter {
                            mask shr it.ordinal and 1 == 1
                        }.toSet(),
                monthlyBy = MonthlyBy.valueOf(json.getString("monthlyBy")),
                until = json.optString("until").ifEmpty { null }?.let(LocalDate::parse),
                count = json.getInt("count"),
            )
        }
    }
}

fun weekOfMonth(date: LocalDate) = (date.dayOfMonth - 1) / 7 + 1

data class Event(
    val id: Int = 0,
    val uid: String = UUID.randomUUID().toString(),
    val title: String = "",
    val start: LocalDateTime,
    val end: LocalDateTime = start,
    val allDay: Boolean = false,
    val zone: String = ZoneId.systemDefault().id,
    val location: String = "",
    val description: String = "",
    val repeat: Repeat? = null,
    val exceptions: Set<LocalDate> = emptySet(),
    val reminders: List<Int> = listOf(10),
    val category: String = "",
    val color: Int = EVENT_COLORS.first(),
    val task: Boolean = false,
    val done: Set<LocalDate> = emptySet(),
    val busy: Boolean = true,
) {
    val duration: Duration get() =
        Duration
            .between(
                start,
                end,
            ).coerceAtLeast(Duration.ZERO)

    fun dates(from: LocalDate = start.toLocalDate()): Sequence<LocalDate> {
        val first = start.toLocalDate()
        val rule = repeat ?: return sequenceOf(first).filter { it !in exceptions }
        val skip = if (rule.count > 0) 0 else rule.periodsBefore(first, from)
        val all =
            generateSequence(skip) { it + 1 }
                .flatMap { rule.candidates(first, it) }
                .filter { it >= first }
                .takeWhile { it.year < 3000 && (rule.until == null || it <= rule.until) }
        val counted = if (rule.count > 0) all.take(rule.count) else all
        return counted.filter { it !in exceptions }
    }

    fun occurrences(
        from: LocalDate,
        to: LocalDate,
    ): List<Occurrence> {
        val span = ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate())
        return dates(from.minusDays(span + 1))
            .dropWhile { it.plusDays(span + 1) < from }
            .takeWhile { it <= to.plusDays(1) }
            .map { Occurrence(this, it) }
            .filter { it.lastDay >= from && it.firstDay <= to }
            .toList()
    }

    fun matches(query: String) =
        listOf(title, location, description, category)
            .any { it.contains(query, ignoreCase = true) }

    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("uid", uid)
            .put("title", title)
            .put("start", start.toString())
            .put("end", end.toString())
            .put("allDay", allDay)
            .put("zone", zone)
            .put("location", location)
            .put("description", description)
            .put("repeat", repeat?.toJson())
            .put("exceptions", JSONArray(exceptions.map(LocalDate::toString)))
            .put("reminders", JSONArray(reminders))
            .put("category", category)
            .put("color", color)
            .put("task", task)
            .put("done", JSONArray(done.map(LocalDate::toString)))
            .put("busy", busy)

    companion object {
        fun fromJson(json: JSONObject) =
            Event(
                id = json.getInt("id"),
                uid = json.getString("uid"),
                title = json.getString("title"),
                start = parseTime(json.getString("start")),
                end = parseTime(json.getString("end")),
                allDay = json.getBoolean("allDay"),
                zone =
                    json.getString("zone").takeIf { it in ZoneId.getAvailableZoneIds() }
                        ?: ZoneId.systemDefault().id,
                location = json.getString("location"),
                description = json.getString("description"),
                repeat = json.optJSONObject("repeat")?.let(Repeat::fromJson),
                exceptions = dates(json.getJSONArray("exceptions")),
                reminders =
                    json.getJSONArray("reminders").let { array ->
                        List(array.length()) { array.getInt(it) }
                    },
                category = json.getString("category"),
                color = json.getInt("color"),
                task = json.getBoolean("task"),
                done = dates(json.getJSONArray("done")),
                busy = json.getBoolean("busy"),
            )

        private fun parseTime(text: String) =
            LocalDateTime.parse(text).also { require(it.year in 1900..2999) }

        private fun dates(array: JSONArray) =
            List(array.length()) { LocalDate.parse(array.getString(it)) }.toSet()
    }
}

data class Occurrence(
    val event: Event,
    val date: LocalDate,
) {
    val start: ZonedDateTime get() =
        if (event.allDay) {
            date.atStartOfDay(ZoneId.systemDefault())
        } else {
            date
                .atTime(event.start.toLocalTime())
                .atZone(ZoneId.of(event.zone))
                .withZoneSameInstant(ZoneId.systemDefault())
        }

    val end: ZonedDateTime get() = start.plus(event.duration)

    val firstDay: LocalDate get() = start.toLocalDate()

    val lastDay: LocalDate get() {
        val last = end.minusNanos(1).toLocalDate()
        return if (last < firstDay) firstDay else last
    }

    val done get() = date in event.done

    fun covers(day: LocalDate) = day in firstDay..lastDay
}
