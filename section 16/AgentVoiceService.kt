package com.user.agent.system

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.TextView
import com.user.agent.schedule.ALARM_TITLE
import com.user.agent.schedule.AlarmScheduler
import com.user.agent.schedule.ParseResult
import com.user.agent.schedule.ScheduleDb
import com.user.agent.schedule.ScheduleEvent
import com.user.agent.schedule.ScheduleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** Returns the reply to speak, or null to pass the command to the next tier. */
typealias Tier = suspend (Context, String) -> String?

/** Plug-in points for other steps. Set them in Application.onCreate. */
object AgentHooks {
    /** Steps 14 + 15: record, check the speaker, transcribe. Null = nothing or not the owner. */
    @Volatile var listen: (suspend (Context) -> String?)? = null
    @Volatile var localRouter: Tier? = null   // Step 13
    @Volatile var replaySkill: Tier? = null   // Step 13
    @Volatile var localLlm: Tier? = null      // Step 17
    @Volatile var cloudAgent: Tier? = null    // Step 11, must register its job with the STOP button
}

object AgentCascade {
    private const val TAG = "AgentCascade"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var running: Job? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = CompletableDeferred<Boolean>()

    /** Runs outside the voice window, so closing the window does not stop the task. */
    fun run(context: Context, command: String) {
        val app = context.applicationContext
        stop()
        running = scope.launch {
            val reply = try {
                withContext(Dispatchers.Default) { answer(app, command) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Command failed", e)
                "Sorry, that failed."
            }
            speak(app, reply)
        }
    }

    fun stop() {
        running?.cancel()
        tts?.stop()
    }

    private suspend fun answer(context: Context, command: String): String {
        val locked = context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        // Tier 1: schedule. Safe on the lock screen.
        val parsed = ScheduleParser().parse(command)
        if (parsed is ParseResult.Parsed) return save(context, parsed.events)
        // Everything else can read private data or control the phone.
        if (locked) return "Unlock your phone first."
        AgentNotifListener.handle(context, command)?.let { return it }
        val tiers = listOf(
            AgentHooks.localRouter, AgentHooks.replaySkill,
            AgentHooks.localLlm, AgentHooks.cloudAgent
        )
        for (tier in tiers) tier?.invoke(context, command)?.let { return it }
        return "I can't do that yet."
    }

    private suspend fun save(context: Context, events: List<ScheduleEvent>): String {
        ScheduleDb.get(context).events().saveParsed(events)
        AlarmScheduler(context).rescheduleAllUpcoming()
        if (!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            return "Saved, but notifications are off, so the alarm cannot ring."
        }
        val first = events.first()
        val what = if (first.title == ALARM_TITLE) "alarm" else first.title
        val day = when {
            first.isRecurring -> "every week"
            first.epochDate == LocalDate.now().toEpochDay() -> "today"
            else -> "tomorrow"
        }
        return "Saved $what at ${first.startTime}, $day."
    }

    private suspend fun speak(context: Context, text: String) {
        val engine = tts ?: run {
            ttsReady = CompletableDeferred()
            TextToSpeech(context) { ttsReady.complete(it == TextToSpeech.SUCCESS) }
                .also { tts = it }
        }
        if (ttsReady.await()) {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
        } else {
            Log.e(TAG, "Text to speech is not available")
            engine.shutdown()
            tts = null // try again next time
        }
    }
}

/** Android keeps this running while the app is the default assistant. */
class AgentVoiceService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        instance = this
    }

    override fun onShutdown() {
        instance = null
        super.onShutdown()
    }

    companion object {
        @Volatile private var instance: AgentVoiceService? = null

        /** For the wake word (Step 14). False if the app is not the default assistant. */
        fun wake(): Boolean {
            val service = instance ?: return false
            service.showSession(Bundle(), 0)
            return true
        }
    }
}

class AgentSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AgentSession(this)
}

private class AgentSession(context: Context) : VoiceInteractionSession(context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var listening: Job? = null

    override fun onCreateContentView(): View = TextView(context).apply {
        text = "Listening…"
        textSize = 22f
        gravity = Gravity.CENTER
        setPadding(48, 48, 48, 96)
        setBackgroundColor(0xEE202124.toInt())
        setTextColor(0xFFFFFFFF.toInt())
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        AgentCascade.stop() // do not record our own voice
        listening?.cancel()
        listening = scope.launch {
            val listen = AgentHooks.listen
            val command = try {
                listen?.invoke(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("AgentSession", "Listening failed", e)
                null
            }
            if (listen == null) Log.w("AgentSession", "Voice input (Step 15) is not connected")
            if (!command.isNullOrBlank()) AgentCascade.run(context, command)
            hide() // leave the screen free for the agent
        }
    }

    override fun onHide() {
        listening?.cancel()
        super.onHide()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Only exists because Android requires one. Step 15 must not use the default recognizer. */
class AgentRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, listener: Callback?) {
        listener?.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}
