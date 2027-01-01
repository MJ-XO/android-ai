package com.user.agent.schedule

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime

fun morningBriefing(all: List<ScheduleEvent>, now: LocalDateTime): String {
    val greeting = if (now.hour < 12) "Good morning." else "Hello."
    val events = eventsOn(all, LocalDate.from(now)).filter { it.title != ALARM_TITLE }
    if (events.isEmpty()) return "$greeting You have nothing scheduled today."
    val list = events.joinToString("; ") { e ->
        "${e.title} at ${e.startTime}" + (e.location?.let { " in $it" } ?: "")
    }
    return "$greeting Today you have: $list."
}

class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val start = intent.getStringExtra(EXTRA_START).orEmpty()
        val notifications = app.getSystemService(NotificationManager::class.java)

        when (intent.action) {
            ACTION_RING -> {
                ring(app, notifications, code, title, start)
                reschedule(app) // sets next week's alarm
            }
            ACTION_SNOOZE -> {
                notifications.cancel(code)
                // Negative code: a reschedule will not cancel the snooze.
                val snoozeCode = if (code < 0) code else -code - 1
                AlarmScheduler(app).schedule(
                    snoozeCode, System.currentTimeMillis() + SNOOZE_MILLIS, title, start
                )
            }
            ACTION_DISMISS -> {
                notifications.cancel(code)
                inBackground { brief(app, notifications) }
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> reschedule(app)
        }
    }

    private fun reschedule(context: Context) =
        inBackground { AlarmScheduler(context).rescheduleAllUpcoming() }

    private fun inBackground(work: suspend () -> Unit) {
        val result = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                work()
            } catch (e: Exception) {
                Log.e(TAG, "Alarm work failed", e)
            } finally {
                result.finish()
            }
        }
    }

    private fun ring(
        context: Context, notifications: NotificationManager,
        code: Int, title: String, start: String
    ) {
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_ALARM, "Alarms", NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(sound, audio)
                enableVibration(true)
            }
        )
        val screen = PendingIntent.getActivity(
            context, code,
            Intent(context, AlarmRingActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_CODE, code)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_START, start),
            FLAGS
        )
        fun button(action: String) = PendingIntent.getBroadcast(
            context, code,
            Intent(context, AlarmReceiver::class.java).setAction(action)
                .putExtra(EXTRA_CODE, code)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_START, start),
            FLAGS
        )
        val notification = Notification.Builder(context, CHANNEL_ALARM)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText("Starts at $start")
            .setCategory(Notification.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(screen)
            .setFullScreenIntent(screen, true)
            .setDeleteIntent(button(ACTION_DISMISS)) // swiped away
            .setTimeoutAfter(RING_LIMIT_MILLIS)
            .addAction(Notification.Action.Builder(null, "Dismiss", button(ACTION_DISMISS)).build())
            .addAction(Notification.Action.Builder(null, "Snooze", button(ACTION_SNOOZE)).build())
            .build()
        // Repeat the sound until the user acts.
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        notifications.notify(code, notification)
    }

    private suspend fun brief(context: Context, notifications: NotificationManager) {
        val text = morningBriefing(
            ScheduleDb.get(context).events().all(), LocalDateTime.now()
        )
        Log.i(TAG, text)
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL_BRIEF, "Briefing", NotificationManager.IMPORTANCE_DEFAULT)
        )
        notifications.notify(
            BRIEF_ID,
            Notification.Builder(context, CHANNEL_BRIEF)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Today")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
        )
        onBriefing?.invoke(context, text)
    }

    companion object {
        const val ACTION_RING = "com.user.agent.ALARM_RING"
        const val ACTION_DISMISS = "com.user.agent.ALARM_DISMISS"
        const val ACTION_SNOOZE = "com.user.agent.ALARM_SNOOZE"
        const val EXTRA_CODE = "code"
        const val EXTRA_TITLE = "title"
        const val EXTRA_START = "start"

        /** Step 15 sets this (from Application.onCreate) to speak the text. */
        @Volatile var onBriefing: ((Context, String) -> Unit)? = null

        private const val TAG = "AlarmReceiver"
        private const val CHANNEL_ALARM = "alarms"
        private const val CHANNEL_BRIEF = "briefing"
        private const val BRIEF_ID = Int.MIN_VALUE
        private const val SNOOZE_MILLIS = 9 * 60_000L
        private const val RING_LIMIT_MILLIS = 10 * 60_000L
        private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    }
}

/** Full-screen ring page, shown over the lock screen. The notification plays the sound. */
class AlarmRingActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show()
    }

    private fun show() {
        val label = TextView(this).apply {
            text = "${intent.getStringExtra(AlarmReceiver.EXTRA_TITLE)}\n" +
                "Starts at ${intent.getStringExtra(AlarmReceiver.EXTRA_START)}"
            textSize = 28f
            gravity = Gravity.CENTER
        }
        fun button(name: String, action: String) = Button(this).apply {
            text = name
            setOnClickListener {
                sendBroadcast(
                    Intent(this@AlarmRingActivity, AlarmReceiver::class.java)
                        .setAction(action)
                        .putExtras(intent)
                )
                finish()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(label)
            addView(button("Dismiss", AlarmReceiver.ACTION_DISMISS))
            addView(button("Snooze", AlarmReceiver.ACTION_SNOOZE))
        })
    }
}
