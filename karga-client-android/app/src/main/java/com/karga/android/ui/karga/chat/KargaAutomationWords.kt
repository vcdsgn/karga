package com.karga.android.ui.karga.chat

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * A schedule as a person would say it, from the way Hermes writes it (`cron/jobs.py`, `schedule_display`): a cron
 * expression, "every 360m", or "once at …". Only what is certain is put in words; anything else is shown as Hermes
 * wrote it, never guessed at.
 */
internal fun scheduleWords(raw: String, now: LocalDateTime = LocalDateTime.now()): String {
    val text = raw.trim()
    EVERY.matchEntire(text)?.let { match ->
        val count = match.groupValues[1].toLongOrNull() ?: return text
        val minutes = when (match.groupValues[2].lowercase().first()) { 'h' -> count * 60; 'd' -> count * 24 * 60; else -> count }
        return every(minutes)
    }
    ONCE.matchEntire(text)?.let { match ->
        val at = localMoment(match.groupValues[1]) ?: return text
        val moment = momentWords(at, now)
        val relative = listOf("Today", "Tomorrow", "Yesterday", "Last").any { moment.startsWith(it) }
        return "Once, " + if (relative) moment.replaceFirstChar { it.lowercase() } else moment
    }
    return cronWords(text) ?: text
}

private val EVERY = Regex("""every\s+(\d+)\s*(m|min|mins|minutes?|h|hours?|d|days?)""", RegexOption.IGNORE_CASE)
private val ONCE = Regex("""once at (.+)""", RegexOption.IGNORE_CASE)

private fun every(minutes: Long): String = when {
    minutes <= 0 -> "Every $minutes minutes"
    minutes == 1L -> "Every minute"
    minutes == 60L -> "Every hour"
    minutes == 24 * 60L -> "Once a day"
    minutes % (24 * 60) == 0L -> "Every ${minutes / (24 * 60)} days"
    minutes % 60 == 0L -> "Every ${minutes / 60} hours"
    else -> "Every $minutes minutes"
}

/** Five plain fields in words, or null for a pattern that has no short sentence. */
private fun cronWords(expression: String): String? {
    val fields = expression.split(Regex("\\s+"))
    if (fields.size != 5) return null
    val (minute, hour, day, month, weekday) = fields
    if (month != "*") return null
    val everyDay = day == "*" && weekday == "*"
    fun step(field: String) = field.removePrefix("*/").takeIf { field.startsWith("*/") }?.toLongOrNull()
    if (everyDay && hour == "*") {
        if (minute == "*") return every(1)
        // a step that does not divide the hour starts again at each full hour, which "every" would not say
        step(minute)?.let { return if (it > 0 && 60 % it == 0L) every(it) else null }
        val at = minute.toIntOrNull() ?: return null
        return if (at == 0) every(60) else "Every hour at %02d past".format(at)
    }
    if (everyDay && minute == "0") step(hour)?.let { return if (it > 0 && 24 % it == 0L) every(it * 60) else null }
    val at = minute.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
    val hours = hour.split(',').map { part -> part.toIntOrNull()?.takeIf { it in 0..23 } ?: return null }
    val times = joined(hours.map { "%02d:%02d".format(it, at) })
    val days = when {
        everyDay -> "Every day"
        day == "*" -> weekdays(weekday) ?: return null
        weekday == "*" -> "Every month on the ${ordinal(day.toIntOrNull()?.takeIf { it in 1..31 } ?: return null)}"
        else -> return null
    }
    return "$days at $times"
}

private fun weekdays(field: String): String? {
    val names = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")
    fun one(text: String): Int? = (text.toIntOrNull() ?: names.indexOf(text.lowercase()).takeIf { it >= 0 })?.takeIf { it in 0..7 }?.let { it % 7 }
    val days = field.split(',').flatMap { part ->
        val ends = part.split('-')
        val first = one(ends[0]) ?: return null
        if (ends.size == 1) listOf(first) else {
            val last = one(ends[1])?.takeIf { ends.size == 2 } ?: return null
            generateSequence(first) { (it + 1) % 7 }.take(7).toList().let { it.take(it.indexOf(last) + 1) }
        }
    }.toSortedSet()
    return when (days.toSet()) {
        (0..6).toSet() -> "Every day"
        (1..5).toSet() -> "Weekdays"
        setOf(0, 6) -> "Weekends"
        // the week starts on Monday here, as in the schedule step
        else -> joined(days.sortedBy { (it + 6) % 7 }.map { DayOfWeek.of(if (it == 0) 7 else it).getDisplayName(TextStyle.FULL, Locale.ENGLISH) + "s" })
    }
}

private fun ordinal(n: Int): String = n.toString() + when {
    n in 11..13 -> "th"
    n % 10 == 1 -> "st"
    n % 10 == 2 -> "nd"
    n % 10 == 3 -> "rd"
    else -> "th"
}

/** "A", "A and B", "A, B and C". */
internal fun joined(parts: List<String>): String =
    if (parts.size < 2) parts.firstOrNull().orEmpty() else parts.dropLast(1).joinToString(", ") + " and " + parts.last()

/** A moment Hermes sent (ISO 8601, with an offset or without one) on this phone's clock; null when it is none. */
internal fun localMoment(iso: String?, zone: ZoneId = ZoneId.systemDefault()): LocalDateTime? {
    val text = iso?.trim()?.replaceFirst(' ', 'T')?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { OffsetDateTime.parse(text).atZoneSameInstant(zone).toLocalDateTime() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(text) }.getOrNull()
}

/** "Today at 18:00", "Tomorrow at 07:00", "Friday at 17:00" within the week around it, then "3 Jan at 09:00". */
internal fun momentWords(at: LocalDateTime, now: LocalDateTime = LocalDateTime.now()): String {
    val today: LocalDate = now.toLocalDate()
    val date = at.toLocalDate()
    val day = when (date.toEpochDay() - today.toEpochDay()) {
        0L -> "Today"
        1L -> "Tomorrow"
        -1L -> "Yesterday"
        in 2L..6L -> date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        in -6L..-2L -> "Last " + date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
        else -> date.format(DateTimeFormatter.ofPattern(if (date.year == today.year) "d MMM" else "d MMM yyyy", Locale.ENGLISH))
    }
    return "$day at ${at.format(DateTimeFormatter.ofPattern("HH:mm"))}"
}
