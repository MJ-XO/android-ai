package com.user.agent.schedule

import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

sealed class ParseResult {
    data class Parsed(val events: List<ScheduleEvent>) : ParseResult()
    data class NeedsLlm(val rawText: String) : ParseResult()
}

/** Offline regex parser. Anything it does not fully understand becomes NeedsLlm. */
class ScheduleParser(private val clock: Clock = Clock.systemDefaultZone()) {

    private data class Time(val value: LocalTime, val certain: Boolean)

    private companion object {
        const val TIME = """(\d{1,2}(?::\d{2})?(?:\s*(?:am|pm))?)"""

        val ALARM = Regex(
            """(?:(today|tomorrow) )?(?:wake me(?: up)?(?: at)?|set (?:an |a )?alarm (?:for|at)) $TIME""" +
                """(?: (today|tomorrow)| every (.+))?"""
        )
        val CLASS = Regex(
            """i have (?:an? )?(.+?) every (.+?) at $TIME""" +
                """(?:,? (?:and )?(?:it )?takes me (\d{1,3}) ?(?:mins?|minutes) to get ready)?"""
        )
        val SHIFT = Regex(
            """(?:(today|tomorrow) )?my (.+?) (?:(today|tomorrow) )?(?:(?:is|has|got|has been) )?""" +
                """(?:shifted|moved|rescheduled) to $TIME(?: (today|tomorrow))?"""
        )
        val DAY_NAMES = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
        val DAY = Regex(
            """(mon(?:day)?|tue(?:s|sday)?|wed(?:nesday)?|thu(?:rs|rsday)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?)s?"""
        )
    }

    fun parse(rawText: String): ParseResult {
        val text = rawText.lowercase()
            .replace("a.m.", "am").replace("p.m.", "pm")
            .replace(Regex("""\s+"""), " ")
            .trim().trimEnd('.', '!', '?').trim()
        val events = alarm(text) ?: weeklyClass(text) ?: shift(text)
        return if (events == null) ParseResult.NeedsLlm(rawText) else ParseResult.Parsed(events)
    }

    /** Runs deterministic regex first, then falls back to Tier 3 on-device LLM if available. */
    suspend fun parseWithLlm(
        rawText: String,
        llm: com.user.agent.core.LocalLlmEngine?,
    ): ParseResult {
        val local = parse(rawText)
        if (local is ParseResult.Parsed || llm == null || !llm.isAvailable) return local
        val now = LocalDateTime.now(clock)
        val extracted = llm.parseSchedule(rawText, now) ?: return local
        if (extracted.isEmpty()) return local
        return ParseResult.Parsed(
            extracted.map { e ->
                ScheduleEvent(
                    title = e.title,
                    dayOfWeek = e.dayOfWeek,
                    epochDate = e.date?.toEpochDay(),
                    startTime = e.startTime,
                    endTime = e.endTime,
                    location = e.location,
                    prepMinutes = e.prepMinutes,
                    isRecurring = e.isRecurring,
                    confidence = 0.85f,
                    source = "learned",
                )
            }
        )
    }

    private fun alarm(text: String): List<ScheduleEvent>? {
        val m = ALARM.matchEntire(text) ?: return null
        val (before, timeText, after, dayText) = m.destructured
        if (before.isNotEmpty() && (after.isNotEmpty() || dayText.isNotEmpty())) return null
        val time = time(timeText, assumeAfternoon = false) ?: return null
        val confidence = if (time.certain) 1f else 0.7f
        val base = ScheduleEvent(
            title = ALARM_TITLE, startTime = time.value.toString(),
            prepMinutes = 0,   // the spoken time IS the ring time
            isRecurring = dayText.isNotEmpty(), confidence = confidence, source = "voice"
        )
        if (dayText.isNotEmpty()) {
            return days(dayText)?.map { base.copy(dayOfWeek = it) }
        }
        val now = LocalDateTime.now(clock)
        val word = before.ifEmpty { after }
        val date = when {
            word.isNotEmpty() -> date(word)
            time.value.isAfter(now.toLocalTime()) -> now.toLocalDate()
            else -> now.toLocalDate().plusDays(1)
        }
        // "today" with a time that has passed cannot ring.
        if (!date.atTime(time.value).isAfter(now)) return null
        return listOf(base.copy(epochDate = date.toEpochDay()))
    }

    private fun weeklyClass(text: String): List<ScheduleEvent>? {
        val m = CLASS.matchEntire(text) ?: return null
        val (title, dayText, timeText, prep) = m.destructured
        val time = time(timeText, assumeAfternoon = true) ?: return null
        val days = days(dayText) ?: return null
        return days.map {
            ScheduleEvent(
                title = title, dayOfWeek = it, startTime = time.value.toString(),
                prepMinutes = prep.toIntOrNull() ?: 30, isRecurring = true,
                confidence = if (time.certain) 1f else 0.7f, source = "voice"
            )
        }
    }

    private fun shift(text: String): List<ScheduleEvent>? {
        val m = SHIFT.matchEntire(text) ?: return null
        val (first, title, second, timeText, third) = m.destructured
        // Exactly one day word, otherwise we would be guessing the date.
        val word = listOf(first, second, third).singleOrNull { it.isNotEmpty() } ?: return null
        val time = time(timeText, assumeAfternoon = true) ?: return null
        return listOf(
            ScheduleEvent(
                title = title, epochDate = date(word).toEpochDay(), startTime = time.value.toString(),
                isRecurring = false, confidence = if (time.certain) 0.9f else 0.7f, source = "voice"
            )
        )
    }

    private fun date(word: String): LocalDate =
        LocalDate.now(clock).plusDays(if (word == "tomorrow") 1 else 0)

    private fun time(text: String, assumeAfternoon: Boolean): Time? {
        val meridiem = text.takeLast(2).takeIf { it == "am" || it == "pm" }
        val parts = text.removeSuffix("am").removeSuffix("pm").trim().split(":")
        var hour = parts[0].toInt()
        val minute = parts.getOrNull(1)?.toInt() ?: 0
        if (minute > 59) return null
        if (meridiem != null) {
            if (hour !in 1..12) return null
            hour = hour % 12 + if (meridiem == "pm") 12 else 0
        } else {
            if (hour > 23) return null
            // "class at 2" almost always means 14:00.
            if (assumeAfternoon && hour in 1..6 && !parts[0].startsWith("0")) hour += 12
        }
        val certain = meridiem != null || hour == 0 || hour > 12
        return Time(LocalTime.of(hour, minute), certain)
    }

    /** "mon, wed and fri" -> [1, 3, 5]; null if any word is unknown. */
    private fun days(text: String): List<Int>? {
        val words = text.split(Regex("""[\s,&]+""")).filter { it.isNotEmpty() && it != "and" }
        val result = sortedSetOf<Int>()
        for (word in words) {
            when (word) {
                "day" -> result.addAll(1..7)
                "weekday", "weekdays" -> result.addAll(1..5)
                "weekend", "weekends" -> result.addAll(6..7)
                else -> {
                    val name = DAY.matchEntire(word)?.groupValues?.get(1) ?: return null
                    result.add(DAY_NAMES.indexOf(name.take(3)) + 1)
                }
            }
        }
        return result.toList().ifEmpty { null }
    }
}
