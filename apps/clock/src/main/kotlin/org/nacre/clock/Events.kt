package org.nacre.clock

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.UserManager
import android.util.AtomicFile
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val DAY = 24 * 60 * 60 * 1000L
private const val LOOKAHEAD_DAYS = 32L

data class Reminder(
    val occurrence: Occurrence,
    val at: Long,
)

object Events {
    const val CHANNEL = "events"

    private lateinit var context: Context
    private lateinit var file: AtomicFile
    private lateinit var preferences: SharedPreferences

    val ready = MutableStateFlow(false)
    val list = MutableStateFlow(emptyList<Event>())
    val hidden = MutableStateFlow(emptySet<String>())
    val pendingImport = MutableStateFlow<Uri?>(null)

    fun load(application: Context) {
        if (ready.value) return
        if (!application.getSystemService(UserManager::class.java).isUserUnlocked) return
        context = application.applicationContext
        file = AtomicFile(File(context.filesDir, "events.json"))
        preferences = context.getSharedPreferences("calendar", Context.MODE_PRIVATE)
        hidden.value = preferences.getStringSet("hidden", emptySet()).orEmpty()
        list.value = read()
        ready.value = true
        scheduleReminders()
    }

    private fun read(): List<Event> {
        if (!file.baseFile.exists()) return emptyList()
        val array =
            runCatching { JSONArray(file.readFully().decodeToString()) }
                .getOrDefault(JSONArray())
        return List(array.length()) { it }.mapNotNull {
            runCatching { Event.fromJson(array.getJSONObject(it)) }.getOrNull()
        }
    }

    private fun write(events: List<Event>) {
        list.value = events.sortedBy { it.start }
        val stream = file.startWrite()
        runCatching {
            stream.write(
                JSONArray(list.value.map(Event::toJson)).toString().toByteArray(),
            )
            file.finishWrite(stream)
        }.onFailure { file.failWrite(stream) }
        scheduleReminders()
    }

    fun event(id: Int) = list.value.find { it.id == id }

    fun save(event: Event): Event {
        val id = event.id.takeIf { it > 0 } ?: nextId()
        val saved = event.copy(id = id)
        write(list.value.filter { it.id != id } + saved)
        return saved
    }

    fun saveAll(events: List<Event>) {
        var id = nextId()
        val saved = events.map { if (it.id > 0) it else it.copy(id = id++) }
        val ids = saved.map(Event::id).toSet()
        write(list.value.filter { it.id !in ids } + saved)
    }

    fun delete(event: Event) {
        write(list.value.filter { it.id != event.id })
        cancelNotifications(event.id)
    }

    fun import(events: List<Event>): Int {
        val existing = list.value.associateBy(Event::uid)
        saveAll(events.map { it.copy(id = existing[it.uid]?.id ?: 0) })
        return events.size
    }

    fun setHidden(categories: Set<String>) {
        hidden.value = categories
        preferences.edit { putStringSet("hidden", categories) }
    }

    fun toggleDone(occurrence: Occurrence) {
        val event = event(occurrence.event.id) ?: return
        val done =
            if (occurrence.done) {
                event.done - occurrence.date
            } else {
                event.done +
                    occurrence.date
            }
        save(event.copy(done = done))
    }

    private fun nextId() = (list.value.maxOfOrNull(Event::id) ?: 0) + 1

    fun occurrences(
        from: LocalDate,
        to: LocalDate,
        events: List<Event> = list.value,
    ) = events
        .filter { it.category !in hidden.value }
        .flatMap { runCatching { it.occurrences(from, to) }.getOrDefault(emptyList()) }
        .sortedWith(compareBy({ !it.event.allDay }, { it.start }))

    private fun reminders(
        from: Long,
        to: Long,
    ): List<Reminder> {
        val zone = ZoneId.systemDefault()
        val first = Instant.ofEpochMilli(from).atZone(zone).toLocalDate()
        val last =
            Instant
                .ofEpochMilli(to)
                .atZone(zone)
                .toLocalDate()
                .plusDays(29)
        val scheduled =
            list.value.flatMap { event ->
                val occurrences =
                    runCatching { event.occurrences(first, last) }.getOrDefault(emptyList())
                occurrences.flatMap { occurrence ->
                    event.reminders.map {
                        Reminder(
                            occurrence,
                            occurrence.start.toInstant().toEpochMilli() - it * 60_000L,
                        )
                    }
                }
            }
        return (scheduled + snoozed()).filter {
            it.at in (from + 1)..to &&
                !it.occurrence.done
        }
    }

    fun scheduleReminders() {
        val now = System.currentTimeMillis()
        val next = reminders(now, now + LOOKAHEAD_DAYS * DAY).minOfOrNull(Reminder::at)
        val manager = context.getSystemService(AlarmManager::class.java)
        val operation = Scheduler.broadcast(context, "reminder:0")
        if (next == null) return manager.set(AlarmManager.RTC, now + 30 * DAY, operation)
        manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, operation)
    }

    fun remind(application: Context) {
        load(application)
        if (!ready.value) return
        val now = System.currentTimeMillis()
        val from = maxOf(preferences.getLong("checked", now - 60_000), now - DAY)
        reminders(
            from,
            now,
        ).distinctBy { it.occurrence }.forEach { notify(it.occurrence) }
        val remaining = snoozes().filter { it.getLong("at") > now }
        preferences.edit {
            putLong("checked", now)
            putString("snoozes", JSONArray(remaining).toString())
        }
        scheduleReminders()
    }

    fun snooze(
        application: Context,
        key: String,
    ) {
        load(application)
        if (!ready.value) return
        val id = key.substringBefore('/').toIntOrNull() ?: return
        val day = key.substringAfter('/').toLongOrNull() ?: return
        event(id) ?: return
        val at = System.currentTimeMillis() + Store[Option.Snooze] * 60_000L
        val snooze = JSONObject().put("id", id).put("day", day).put("at", at)
        val updated =
            snoozes().filter {
                it.getInt(
                    "id",
                ) != id || it.getLong("day") != day
            }
        preferences.edit { putString("snoozes", JSONArray(updated + snooze).toString()) }
        notificationManager().cancel("$CHANNEL:$id", day.toInt())
        scheduleReminders()
    }

    private fun snoozes(): List<JSONObject> {
        val array =
            runCatching { JSONArray(preferences.getString("snoozes", "[]")) }
                .getOrDefault(JSONArray())
        return List(array.length()) { array.getJSONObject(it) }
    }

    private fun snoozed() =
        snoozes().mapNotNull { snooze ->
            val event = event(snooze.getInt("id")) ?: return@mapNotNull null
            val date = LocalDate.ofEpochDay(snooze.getLong("day"))
            Reminder(Occurrence(event, date), snooze.getLong("at"))
        }

    private fun notify(occurrence: Occurrence) {
        val event = occurrence.event
        val day = occurrence.date.toEpochDay()
        val time =
            if (event.allDay) {
                occurrence.start.format(dateFormatter("EEEdMMM"))
            } else {
                occurrence.start.format(dateFormatter("EEEjmm"))
            }
        val notification =
            Notification
                .Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_calendar)
                .setContentTitle(event.title.ifBlank { "Untitled event" })
                .setContentText(
                    listOf(
                        time,
                        event.location,
                    ).filter(String::isNotBlank).joinToString(" · "),
                ).setContentIntent(openTab(context, Tab.Calendar))
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_EVENT)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(
                    Notification
                        .Builder(context, CHANNEL)
                        .setSmallIcon(R.drawable.ic_calendar)
                        .setContentTitle("Event reminder")
                        .build(),
                )
                .addAction(
                    quickAction(context, "Snooze", "event-snooze:${event.id}/$day"),
                ).build()
        notificationManager().notify("$CHANNEL:${event.id}", day.toInt(), notification)
    }

    private fun cancelNotifications(id: Int) {
        notificationManager()
            .activeNotifications
            .filter { it.tag == "$CHANNEL:$id" }
            .forEach { notificationManager().cancel(it.tag, it.id) }
    }

    private fun notificationManager() =
        context.getSystemService(NotificationManager::class.java)

    fun readImport(uri: Uri): List<Event> {
        require(uri.scheme == "content") { "Unsupported file" }
        val bytes =
            context.contentResolver.openInputStream(uri)?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    require(output.size() <= MAX_ICS_BYTES) { "File too large" }
                }
                output.toByteArray()
            } ?: error("Cannot open file")
        return parseIcs(bytes.decodeToString())
    }

    fun export(uri: Uri) {
        context.contentResolver.openOutputStream(uri, "wt")?.use {
            it.write(writeIcs(list.value).toByteArray())
        } ?: error("Cannot open file")
    }
}
