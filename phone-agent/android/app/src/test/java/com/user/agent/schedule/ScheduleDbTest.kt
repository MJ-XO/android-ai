package com.user.agent.schedule

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class ScheduleDbTest {
    private val db = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(), ScheduleDb::class.java
    ).build()

    @After fun close() = db.close()

    @Test fun shiftKeepsTitleAndPrep() = runBlocking {
        val date = LocalDate.of(2027, 1, 1)
        val weekly = ScheduleEvent(title = "math class", dayOfWeek = 5, startTime = "09:00",
            prepMinutes = 45, isRecurring = true, confidence = 1f, source = "voice")
        val shift = ScheduleEvent(title = "class", epochDate = date.toEpochDay(), startTime = "11:00",
            isRecurring = false, confidence = 0.9f, source = "voice")
        db.events().saveParsed(listOf(weekly))
        db.events().saveParsed(listOf(shift))
        db.events().saveParsed(listOf(shift.copy(startTime = "12:00")))

        val saved = db.events().byEpochDate(date.toEpochDay()).single()
        assertEquals("math class", saved.title)
        assertEquals("12:00", saved.startTime)
        assertEquals(45, saved.prepMinutes)
    }
}
