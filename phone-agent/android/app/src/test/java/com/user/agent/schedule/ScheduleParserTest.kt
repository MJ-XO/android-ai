package com.user.agent.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

class ScheduleParserTest {
    // Thursday 2026-12-31, 20:00
    private val now = LocalDateTime.of(2026, 12, 31, 20, 0)
    private val parser = ScheduleParser(Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC))
    private val tomorrow = LocalDate.of(2027, 1, 1)

    private fun parsed(text: String) = (parser.parse(text) as ParseResult.Parsed).events

    @Test fun passedAlarmTimeRollsToTomorrow() {
        val e = parsed("Wake me at 7:30").single()
        assertEquals("07:30", e.startTime)
        assertEquals(tomorrow.toEpochDay(), e.epochDate)
        assertEquals(0, e.prepMinutes)
    }

    @Test fun alarmWithMeridiem() {
        assertEquals("06:45", parsed("set alarm for 6:45 a.m.").single().startTime)
    }

    @Test fun recurringClassWithPrep() {
        val events = parsed("I have math lab every Monday and Wednesday at 9am, takes me 45 mins to get ready")
        assertEquals(listOf(1, 3), events.map { it.dayOfWeek })
        assertTrue(events.all { it.prepMinutes == 45 && it.title == "math lab" })
    }

    @Test fun shiftedClass() {
        val e = parsed("tomorrow my class shifted to 11 AM").single()
        assertEquals("11:00", e.startTime)
        assertEquals(tomorrow.toEpochDay(), e.epochDate)
    }

    @Test fun unclearTextGoesToLlm() {
        listOf(
            "wake me before my lab", "set alarm for 13 pm", "set alarm for 7:75",
            "my class moved to 11", "today wake me at 7 am",
            "i have gym every other day at 6"
        ).forEach { assertTrue(it, parser.parse(it) is ParseResult.NeedsLlm) }
    }

    @Test fun oneOffReplacesThatDaysClassOnly() {
        val weekly = ScheduleEvent(id = 1, title = "math class", dayOfWeek = 5, startTime = "09:00",
            isRecurring = true, confidence = 1f, source = "voice")
        val moved = weekly.copy(id = 2, dayOfWeek = null, epochDate = tomorrow.toEpochDay(),
            startTime = "11:00", isRecurring = false)
        assertEquals(listOf(moved), eventsOn(listOf(weekly, moved), tomorrow))
        assertEquals(listOf(weekly), eventsOn(listOf(weekly, moved), tomorrow.plusWeeks(1)))
        assertEquals(moved, nextUpcoming(listOf(weekly, moved), now)?.first)
    }
}
