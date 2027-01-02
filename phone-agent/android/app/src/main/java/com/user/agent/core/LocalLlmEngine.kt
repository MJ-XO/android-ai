package com.user.agent.core

import android.app.ActivityManager
import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One event read by the model. Names match ScheduleEvent; [date] is not yet epochDate. */
data class LlmEvent(
    val title: String,
    val dayOfWeek: Int?,      // 1 = Monday ... 7 = Sunday, weekly events only
    val date: LocalDate?,     // one-off events only
    val startTime: String,    // HH:mm
    val endTime: String?,
    val location: String?,
    val prepMinutes: Int,     // the alarm rings at startTime - prepMinutes
    val isRecurring: Boolean,
)

/**
 * Tier 3: a small offline model for schedule text and intent choice only.
 * Every failure returns null, so the caller can fall back to Tier 4.
 * Keep ONE instance for the whole app: each loaded copy costs a lot of RAM.
 */
class LocalLlmEngine(context: Context) {

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("local_llm", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var engine: Engine? = null
    private var idleJob: Job? = null

    private val modelFile: File?
        get() = app.getExternalFilesDir(null)?.let { File(it, MODEL_FILE) }

    /** An "8 GB" phone reports a bit less than 8 GB, hence the 7 GiB limit. */
    val hasEnoughRam: Boolean
        get() {
            val info = ActivityManager.MemoryInfo()
            app.getSystemService(ActivityManager::class.java).getMemoryInfo(info)
            return info.totalMem >= 7L * 1024 * 1024 * 1024
        }

    /** The settings toggle. Off by default on phones with little RAM. */
    var isEnabled: Boolean
        get() = prefs.getBoolean("enabled", hasEnoughRam)
        set(value) {
            prefs.edit().putBoolean("enabled", value).apply()
            if (!value) scope.launch { unload() }
        }

    val isModelInstalled: Boolean
        get() = (modelFile?.length() ?: 0L) > 0L

    val isAvailable: Boolean
        get() = isEnabled && isModelInstalled

    /** Copy a model the user picked. The temp file stops half copies being loaded. */
    suspend fun importModel(source: InputStream): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val target = modelFile ?: return@withLock false
            val temp = File(target.path + ".part")
            try {
                close()
                source.use { input -> temp.outputStream().use { input.copyTo(it) } }
                temp.renameTo(target)
            } catch (e: Exception) {
                false
            } finally {
                temp.delete()
            }
        }
    }

    suspend fun deleteModel(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            close()
            val file = modelFile ?: return@withLock false
            !file.exists() || file.delete()
        }
    }

    /** Free the RAM now. Also call this from Application.onTrimMemory. */
    suspend fun unload() = withContext(Dispatchers.IO) { mutex.withLock { close() } }

    /** Returns null if unsure or unavailable, never a guessed event. */
    suspend fun parseSchedule(text: String, now: LocalDateTime = LocalDateTime.now()): List<LlmEvent>? {
        val today = now.toLocalDate()
        val weekday = today.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US)
        val system = """
            You turn one request into schedule JSON. Reply with JSON only, no other text.
            Format: {"events":[{"title":"","dayOfWeek":null,"date":null,"startTime":"HH:mm","endTime":null,"location":null,"prepMinutes":30,"isRecurring":false}]}
            startTime is when the class or event starts, in 24-hour time. Never subtract from it.
            "wake me 30 mins before my 9am lab" means startTime "09:00" and prepMinutes 30.
            "wake me at 7" means title "Wake up", startTime "07:00" and prepMinutes 0.
            If no lead time is said, prepMinutes is 30.
            Weekly events: isRecurring true, dayOfWeek 1 (Monday) to 7 (Sunday), one event per day, date null.
            One-off events: isRecurring false, date "YYYY-MM-DD", dayOfWeek null.
            If the time or the day is unclear, reply {"events":[]}.
        """.trimIndent()
        val prompt = "Today is $weekday $today. Tomorrow is ${today.plusDays(1)}. " +
            "Time now is %02d:%02d.\nRequest: %s".format(Locale.US, now.hour, now.minute, "%s")
        // The request is added by replace, so "%" in it cannot break formatting.
        val reply = generate(system, prompt.replace("%s", text.take(MAX_INPUT))) ?: return null
        return parseEvents(reply, today)
    }

    /** Pick one of [labels] for [text], or null if none fits. */
    suspend fun classifyIntent(text: String, labels: List<String>): String? {
        if (labels.isEmpty()) return null
        val system = "Pick the label that fits the request. Reply with the label only. " +
            "Reply none if no label fits. Labels: ${labels.joinToString(", ")}"
        val reply = generate(system, text.take(MAX_INPUT)) ?: return null
        val answer = reply.trim().trim('"', '.', '`')
        return labels.firstOrNull { it.equals(answer, ignoreCase = true) }
    }

    private suspend fun generate(system: String, prompt: String): String? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!isAvailable) return@withLock null
            idleJob?.cancel()
            try {
                val config = ConversationConfig(
                    systemInstruction = Contents.of(system),
                    samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0),
                )
                // A new conversation each time, so old requests never leak in.
                load().createConversation(config).use { it.sendMessage(prompt).toString() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                close()
                null
            } catch (e: LinkageError) {
                null // native library missing on this device
            } catch (e: OutOfMemoryError) {
                close()
                null
            } finally {
                scheduleUnload()
            }
        }
    }

    // Call only while holding the mutex.
    private fun load(): Engine {
        engine?.let { return it }
        val created = Engine(
            EngineConfig(
                modelPath = requireNotNull(modelFile).absolutePath,
                backend = Backend.CPU(), // slower than GPU, but works on more phones
                cacheDir = app.cacheDir.absolutePath,
            )
        )
        try {
            created.initialize() // can take about 10 seconds
        } catch (e: Throwable) {
            runCatching { created.close() }
            throw e
        }
        engine = created
        return created
    }

    // Call only while holding the mutex.
    private fun close() {
        runCatching { engine?.close() }
        engine = null
    }

    private fun scheduleUnload() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            mutex.withLock { close() }
        }
    }

    companion object {
        const val MODEL_FILE = "gemma-4-E2B-it.litertlm"
        private const val IDLE_TIMEOUT_MS = 60_000L
        private const val MAX_INPUT = 500
        private val TIME = Regex("([01]\\d|2[0-3]):[0-5]\\d")

        /** Strict check of the model's reply. One bad event rejects the whole reply. */
        internal fun parseEvents(reply: String, today: LocalDate): List<LlmEvent>? {
            val start = reply.indexOf('{')
            val end = reply.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val root = runCatching { Json.parseToJsonElement(reply.substring(start, end + 1)) }
                .getOrNull() as? JsonObject ?: return null
            val items = root["events"] as? JsonArray ?: return null
            if (items.isEmpty() || items.size > 14) return null
            return items.map { parseEvent(it as? JsonObject ?: return null, today) ?: return null }
        }

        private fun parseEvent(item: JsonObject, today: LocalDate): LlmEvent? {
            fun field(name: String): String? =
                (item[name] as? JsonPrimitive)
                    ?.takeUnless { it is JsonNull }
                    ?.content
                    ?.trim()
                    ?.ifEmpty { null }

            val startTime = field("startTime")?.takeIf { TIME.matches(it) } ?: return null
            val recurring = field("isRecurring") == "true"
            val day = field("dayOfWeek")?.toIntOrNull()?.takeIf { it in 1..7 }
            val date = field("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            if (recurring && day == null) return null
            if (!recurring && (date == null || date.isBefore(today))) return null
            val prep = field("prepMinutes")?.toIntOrNull() ?: 30
            if (prep !in 0..600) return null
            return LlmEvent(
                title = field("title")?.take(100) ?: return null,
                dayOfWeek = if (recurring) day else null,
                date = if (recurring) null else date,
                startTime = startTime,
                endTime = field("endTime")?.takeIf { TIME.matches(it) },
                location = field("location")?.take(100),
                prepMinutes = prep,
                isRecurring = recurring,
            )
        }
    }
}
