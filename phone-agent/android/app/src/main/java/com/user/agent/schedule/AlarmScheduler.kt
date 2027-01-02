package com.user.agent.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.AlarmClock
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** Next ring time of each event: startTime - prepMinutes, strictly after [now]. */
fun upcomingAlarms(all: List<ScheduleEvent>, now: LocalDateTime): List<Pair<ScheduleEvent, LocalDateTime>> {
    val today = now.toLocalDate()
    // 15 days: a weekly class moved this week must still find next week's date.
    val dates = (0L..14L).map { today.plusDays(it) } +
        all.mapNotNull { e -> e.epochDate?.let(LocalDate::ofEpochDay) }.filter { it >= today }
    return dates.distinct().sorted()
        .flatMap { date ->
            eventsOn(all, date).map {
                it to date.atTime(LocalTime.parse(it.startTime)).minusMinutes(it.prepMinutes.toLong())
            }
        }
        .filter { it.second.isAfter(now) }
        .sortedBy { it.second }
        .distinctBy { it.first.id }
}

class AlarmScheduler(context: Context) {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(AlarmManager::class.java)
    private val saved = this.context.getSharedPreferences("alarm_scheduler", Context.MODE_PRIVATE)

    /** Call this after every change to the schedule. */
    suspend fun rescheduleAllUpcoming() = lock.withLock {
        val events = ScheduleDb.get(context).events().all()
        // Cancel what we set before, so deleted or moved events do not ring.
        saved.getStringSet(KEY_IDS, emptySet()).orEmpty().forEach { cancel(it.toInt()) }
        val set = mutableSetOf<String>()
        for ((event, time) in upcomingAlarms(events, LocalDateTime.now())) {
            val code = event.id.toInt()
            val millis = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            if (schedule(code, millis, event.title, event.startTime)) {
                set.add(code.toString())
                Log.i(TAG, "Alarm $code '${event.title}' set for $time")
            }
        }
        saved.edit().putStringSet(KEY_IDS, set).apply()
    }

    /** False if Android does not allow exact alarms. */
    fun schedule(code: Int, triggerAtMillis: Long, title: String, startTime: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !manager.canScheduleExactAlarms()) {
            Log.e(TAG, "Exact alarm permission is off, '$title' not set")
            return false
        }
        val show = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(AlarmClock.ACTION_SHOW_ALARMS)
        val showIntent = PendingIntent.getActivity(context, 0, show, FLAGS)
        manager.setAlarmClock(
            AlarmManager.AlarmClockInfo(triggerAtMillis, showIntent),
            PendingIntent.getBroadcast(context, code, ringIntent(code, title, startTime), FLAGS)
        )
        return true
    }

    private fun cancel(code: Int) {
        manager.cancel(
            PendingIntent.getBroadcast(context, code, ringIntent(code, "", ""), FLAGS)
        )
    }

    // Extras do not count when Android matches PendingIntents, so cancel() still finds it.
    private fun ringIntent(code: Int, title: String, startTime: String) =
        Intent(context, AlarmReceiver::class.java)
            .setAction(AlarmReceiver.ACTION_RING)
            .putExtra(AlarmReceiver.EXTRA_CODE, code)
            .putExtra(AlarmReceiver.EXTRA_TITLE, title)
            .putExtra(AlarmReceiver.EXTRA_START, startTime)

    private companion object {
        const val TAG = "AlarmScheduler"
        const val KEY_IDS = "ids"
        const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val lock = Mutex()
    }
}
