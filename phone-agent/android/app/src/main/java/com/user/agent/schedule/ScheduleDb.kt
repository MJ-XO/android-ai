package com.user.agent.schedule

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

const val ALARM_TITLE = "Alarm"

@Entity(tableName = "schedule_events")
data class ScheduleEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val dayOfWeek: Int? = null,      // 1 = Monday ... 7 = Sunday, null for one-off
    val epochDate: Long? = null,     // LocalDate.toEpochDay(), null for recurring
    val startTime: String,           // HH:mm
    val endTime: String? = null,
    val location: String? = null,
    val prepMinutes: Int = 30,
    val isRecurring: Boolean,
    val confidence: Float,
    val source: String               // "voice" | "manual" | "learned"
)

@Entity(tableName = "wake_preferences")
data class WakePreference(
    @PrimaryKey val key: String,
    val value: String,
    val updatedAt: Long
)

/** True if a spoken title ("class") can refer to a stored one ("math class"). */
private fun titleRefersTo(spoken: String, stored: String): Boolean =
    stored.equals(spoken, ignoreCase = true) || stored.endsWith(" $spoken", ignoreCase = true)

/** Events that really happen on [date]. A one-off with the same title replaces that day's class. */
fun eventsOn(all: List<ScheduleEvent>, date: LocalDate): List<ScheduleEvent> {
    val oneOff = all.filter { !it.isRecurring && it.epochDate == date.toEpochDay() }
    val weekly = all.filter { it.isRecurring && it.dayOfWeek == date.dayOfWeek.value }
    val replaced = oneOff.map { it.title }.filter { it != ALARM_TITLE }.mapNotNull { title ->
        weekly.singleOrNull { it.title.equals(title, ignoreCase = true) }?.id
    }.toSet()
    return (oneOff + weekly.filter { it.id !in replaced }).sortedBy { it.startTime }
}

/** First event starting after [now], with its date and time. */
fun nextUpcoming(all: List<ScheduleEvent>, now: LocalDateTime): Pair<ScheduleEvent, LocalDateTime>? {
    val today = now.toLocalDate()
    // 8 days covers a weekly class whose time already passed today.
    val dates = (0L..7L).map { today.plusDays(it) } +
        all.mapNotNull { e -> e.epochDate?.let(LocalDate::ofEpochDay) }.filter { it >= today }
    for (date in dates.distinct().sorted()) {
        for (event in eventsOn(all, date)) {
            val at = date.atTime(LocalTime.parse(event.startTime))
            if (at.isAfter(now)) return event to at
        }
    }
    return null
}

@Dao
abstract class ScheduleDao {
    @Insert abstract suspend fun insert(event: ScheduleEvent): Long
    @Update abstract suspend fun update(event: ScheduleEvent)
    @Delete abstract suspend fun delete(event: ScheduleEvent)

    @Query("SELECT * FROM schedule_events WHERE id = :id")
    abstract suspend fun byId(id: Long): ScheduleEvent?

    @Query("SELECT * FROM schedule_events")
    abstract suspend fun all(): List<ScheduleEvent>

    @Query("SELECT * FROM schedule_events WHERE dayOfWeek = :day ORDER BY startTime")
    abstract suspend fun byDayOfWeek(day: Int): List<ScheduleEvent>

    @Query("SELECT * FROM schedule_events WHERE epochDate = :epochDate ORDER BY startTime")
    abstract suspend fun byEpochDate(epochDate: Long): List<ScheduleEvent>

    suspend fun next(now: LocalDateTime = LocalDateTime.now()) = nextUpcoming(all(), now)

    /** Saves parser output without duplicates; a shifted class keeps its title, prep time and place. */
    @Transaction
    open suspend fun saveParsed(events: List<ScheduleEvent>) {
        for (incoming in events) {
            val stored = all()
            var event = incoming
            var shifted = false
            val date = event.epochDate?.let(LocalDate::ofEpochDay)
            if (date != null && event.title != ALARM_TITLE) {
                val match = stored.singleOrNull {
                    it.isRecurring && it.dayOfWeek == date.dayOfWeek.value &&
                        titleRefersTo(event.title, it.title)
                }
                if (match != null) {
                    shifted = true
                    event = event.copy(
                        title = match.title,
                        prepMinutes = match.prepMinutes,
                        location = event.location ?: match.location
                    )
                }
            }
            stored.filter {
                it.isRecurring == event.isRecurring &&
                    it.dayOfWeek == event.dayOfWeek && it.epochDate == event.epochDate &&
                    it.title.equals(event.title, ignoreCase = true) &&
                    (shifted || it.startTime == event.startTime)
            }.forEach { delete(it) }
            insert(event)
        }
    }
}

@Dao
interface WakePreferenceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(preference: WakePreference)

    @Query("SELECT * FROM wake_preferences WHERE `key` = :key")
    suspend fun get(key: String): WakePreference?

    @Query("SELECT * FROM wake_preferences")
    suspend fun all(): List<WakePreference>

    @Query("DELETE FROM wake_preferences WHERE `key` = :key")
    suspend fun delete(key: String)
}

@Database(entities = [ScheduleEvent::class, WakePreference::class], version = 1, exportSchema = false)
abstract class ScheduleDb : RoomDatabase() {
    abstract fun events(): ScheduleDao
    abstract fun preferences(): WakePreferenceDao

    companion object {
        @Volatile private var instance: ScheduleDb? = null

        fun get(context: Context): ScheduleDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, ScheduleDb::class.java, "schedule.db"
            ).build().also { instance = it }
        }
    }
}
