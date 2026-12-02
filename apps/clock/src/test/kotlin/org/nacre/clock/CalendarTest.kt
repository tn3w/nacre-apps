package org.nacre.clock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

class CalendarTest {
    private val fossify =
        """
        BEGIN:VCALENDAR
        BEGIN:VEVENT
        SUMMARY:Team\, sync
        UID:abc
        DTSTART;TZID=Europe/Berlin:20260105T090000
        DTEND;TZID=Europe/Berlin:20260105T100000
        CATEGORIES:Work
        X-SMT-CATEGORY-COLOR:-16776961
        RRULE:FREQ=WEEKLY;INTERVAL=1;BYDAY=MO,WE;COUNT=4
        EXDATE;TZID=Europe/Berlin:20260107T090000
        BEGIN:VALARM
        TRIGGER:-P0DT0H10M0S
        ACTION:DISPLAY
        END:VALARM
        END:VEVENT
        BEGIN:VTODO
        SUMMARY:Shop
        DTSTART;VALUE=DATE:20260110
        STATUS:COMPLETED
        END:VTODO
        END:VCALENDAR
        """.trimIndent()

    @Test
    fun importsFossifyExport() {
        val (event, task) = parseIcs(fossify)
        assertEquals("Team, sync", event.title)
        assertEquals("Work", event.category)
        assertEquals(listOf(10), event.reminders)
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY), event.repeat?.days)
        val dates = event.dates().toList()
        assertEquals(listOf(5, 12, 14).map { LocalDate.of(2026, 1, it) }, dates)
        assertTrue(task.task && task.allDay && LocalDate.of(2026, 1, 10) in task.done)
    }

    @Test
    fun roundTripsExport() {
        val events = parseIcs(fossify)
        val again = parseIcs(writeIcs(events))
        assertEquals(events.map { it.copy(id = 0) }, again.map { it.copy(id = 0) })
    }

    @Test
    fun repeatsMonthlyOnLastWeekday() {
        val start = LocalDateTime.of(2026, 1, 30, 8, 0)
        val repeat =
            Repeat(Frequency.MONTHLY, monthlyBy = MonthlyBy.LAST_WEEKDAY, count = 3)
        val dates = Event(start = start, repeat = repeat).dates().toList()
        assertEquals(
            listOf("2026-01-30", "2026-02-27", "2026-03-27"),
            dates.map(LocalDate::toString),
        )
    }

    @Test
    fun skipsMissingDaysAndFindsOccurrencesInRange() {
        val start = LocalDateTime.of(2024, 2, 29, 0, 0)
        val event =
            Event(
                start = start,
                end = start.plusDays(1),
                allDay = true,
                repeat = Repeat(Frequency.YEARLY),
            )
        val found =
            event.occurrences(
                LocalDate.of(2025, 1, 1),
                LocalDate.of(2028, 12, 31),
            )
        assertEquals(listOf(LocalDate.of(2028, 2, 29)), found.map { it.date })
    }

    @Test
    fun ignoresGarbage() {
        assertEquals(0, parseIcs("BEGIN:VEVENT\nDTSTART:nonsense\nEND:VEVENT").size)
    }

    @Test
    fun rejectsHugeDurationAndSkipsAheadQuickly() {
        val ics = "BEGIN:VEVENT\nDTSTART:19000101T000000\nDURATION:P99999999D\n" +
            "RRULE:FREQ=DAILY\nEND:VEVENT"
        val event = parseIcs(ics).single()
        assertEquals(event.start, event.end)
        val day = LocalDate.of(2026, 6, 1)
        assertEquals(listOf(day), event.occurrences(day, day).map { it.date })
    }
}
