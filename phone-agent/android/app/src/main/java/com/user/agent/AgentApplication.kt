package com.user.agent

import android.app.Application
import android.content.Context
import android.util.Log
import com.user.agent.core.AccessibilityDevice
import com.user.agent.core.AgentLoopClient
import com.user.agent.core.LocalLlmEngine
import com.user.agent.core.LocalRouter
import com.user.agent.core.LoopGuard
import com.user.agent.core.LoopResult
import com.user.agent.core.RouteResult
import com.user.agent.core.SafetyGate
import com.user.agent.core.ScreenNode
import com.user.agent.core.SkillReplayer
import com.user.agent.core.Verdict
import com.user.agent.data.AppInventorySync
import com.user.agent.data.LocalSkillDb
import com.user.agent.schedule.AlarmReceiver
import com.user.agent.schedule.AlarmScheduler
import com.user.agent.schedule.ParseResult
import com.user.agent.schedule.ScheduleDb
import com.user.agent.schedule.ScheduleEvent
import com.user.agent.schedule.ScheduleParser
import com.user.agent.system.AgentAccessibility
import com.user.agent.system.AgentCascade
import com.user.agent.system.AgentHooks
import com.user.agent.system.ShizukuBridge
import com.user.agent.voice.CustomVoiceTrainer
import com.user.agent.voice.SpeakerVerifier
import com.user.agent.voice.SpeechToText
import com.user.agent.voice.SttResult
import com.user.agent.voice.TextToSpeech
import com.user.agent.voice.VoiceListener
import com.user.agent.voice.WakeWordEngine
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull

/** Application entry point: wires Tiers 0-4, SafetyGate, alarms, wake word, and gateway sync. */
class AgentApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var inventory: AppInventorySync
        private set
    lateinit var localRouter: LocalRouter
        private set
    lateinit var localLlm: LocalLlmEngine
        private set
    lateinit var stt: SpeechToText
        private set
    lateinit var speakerVerifier: SpeakerVerifier
        private set
    lateinit var customVoiceTrainer: CustomVoiceTrainer
        private set

    override fun onCreate() {
        super.onCreate()
        inventory = AppInventorySync(this)
        localLlm = LocalLlmEngine(this)
        stt = SpeechToText(this)
        speakerVerifier = SpeakerVerifier(this)
        customVoiceTrainer = CustomVoiceTrainer(this)
        localRouter = LocalRouter(this, inventory) { cmd ->
            val verdict = SafetyGate.checkShell(cmd)
            check(SafetyGate.approve(this, verdict)) { "Shell command blocked by SafetyGate" }
            ShizukuBridge.exec(cmd)
        }

        // Warm up offline/custom TTS early.
        TextToSpeech.get(this)

        // Step 06 -> Step 15: speak morning briefing via offline/custom TTS on alarm dismiss.
        AlarmReceiver.onBriefing = { ctx, text ->
            appScope.launch { TextToSpeech.get(ctx).speak(text) }
        }

        // Step 14 -> Step 15 -> Step 16: verified wake-word audio feeds directly into the cascade.
        WakeWordEngine.listener = object : VoiceListener {
            override fun onWake() {
                TextToSpeech.get(this@AgentApplication).stop()
            }

            override fun onCommand(audio: ShortArray) {
                appScope.launch {
                    val floats = FloatArray(audio.size) { audio[it] / 32768f }
                    when (val heard = stt.transcribe(floats)) {
                        is SttResult.Text -> AgentCascade.run(this@AgentApplication, heard.text)
                        is SttResult.Failed -> TextToSpeech.get(this@AgentApplication).speak(heard.reason)
                    }
                }
            }

            override fun onRejected(score: Float) {
                Log.i(TAG, "Rejected unverified voice (score=$score)")
            }

            override fun onError(message: String) {
                Log.w(TAG, "WakeWordEngine error: $message")
            }
        }

        // Tier 0: Button-triggered voice capture.
        AgentHooks.listen = { _ ->
            when (val r = stt.listen()) {
                is SttResult.Text -> r.text
                is SttResult.Failed -> null
            }
        }

        // Tier 1: Deterministic local Intents & Shizuku Shell.
        AgentHooks.localRouter = { _, command ->
            when (val res = localRouter.route(command)) {
                is RouteResult.Handled -> res.reply
                RouteResult.Miss -> null
            }
        }

        // Tier 2: Compiled local skill replay (0 VLM calls).
        AgentHooks.replaySkill = { ctx, command ->
            val client = buildLoopClient(ctx)
            val accessibility = AgentAccessibility.instance
            if (client == null || accessibility == null) {
                null
            } else {
                val replayer = SkillReplayer(
                    dao = LocalSkillDb.get(ctx).skills(),
                    client = client,
                    device = AccessibilityDevice(ctx, accessibility),
                )
                replayer.tryRun(command)?.let { formatLoopResult(it) }
            }
        }

        // Tier 3: Optional on-device Gemma 4 E2B schedule parsing.
        AgentHooks.localLlm = { ctx, command ->
            if (!localLlm.isAvailable) {
                null
            } else {
                when (val parsed = ScheduleParser().parseWithLlm(command, localLlm)) {
                    is ParseResult.Parsed -> {
                        ScheduleDb.get(ctx).events().saveParsed(parsed.events)
                        AlarmScheduler(ctx).rescheduleAllUpcoming()
                        val first = parsed.events.first()
                        "Saved ${first.title} at ${first.startTime}."
                    }
                    is ParseResult.NeedsLlm -> null
                }
            }
        }

        // Tier 4: Linux gateway (/task for non-UI writing/notes/schedule, /step for UI automation).
        AgentHooks.cloudAgent = { ctx, command ->
            runCloudTier(ctx, command)
        }

        // Best-effort initial sync with Linux gateway (silently ignored when offline).
        appScope.launch { syncWithGateway() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) {
            appScope.launch { localLlm.unload() }
        }
    }

    /** Uploads installed app inventory + screen dimensions and pulls active skills from the gateway. */
    suspend fun syncWithGateway(): Boolean {
        val url = BuildConfig.AGENT_BASE_URL
        val secret = BuildConfig.AGENT_SHARED_SECRET
        if (!url.startsWith("https://") || secret.isBlank()) return false
        return runCatching {
            val dummyDevice = AgentAccessibility.instance?.let { AccessibilityDevice(this, it) }
            val client = buildLoopClient(this, requireAccessibility = false) ?: return false
            client.syncDevice(inventory.buildSyncPayload())
            if (dummyDevice != null) {
                val replayer = SkillReplayer(LocalSkillDb.get(this).skills(), client, dummyDevice)
                replayer.sync()
            } else {
                val reply = client.get("/skills/sync")
                com.user.agent.data.SkillMatcher.parseSync(reply)?.let {
                    LocalSkillDb.get(this).skills().replaceAll(it)
                }
            }
            true
        }.onFailure {
            Log.d(TAG, "Gateway sync skipped: ${it.message}")
        }.getOrDefault(false)
    }

    private suspend fun runCloudTier(ctx: Context, command: String): String {
        val url = BuildConfig.AGENT_BASE_URL
        val secret = BuildConfig.AGENT_SHARED_SECRET
        if (!url.startsWith("https://") || secret.isBlank()) {
            return "Configure agent.baseUrl and agent.sharedSecret in local.properties first."
        }
        val accessibility = AgentAccessibility.instance
        if (HEAVY_TASK_HINT.containsMatchIn(command) || accessibility == null) {
            val client = buildLoopClient(ctx, requireAccessibility = false)
                ?: return "Gateway is not configured."
            return runCatching { handleHeavyTask(ctx, client.runHeavyTask(command)) }
                .getOrElse { "Could not reach the gateway: ${it.message}" }
        }

        val client = buildLoopClient(ctx, requireAccessibility = true)
            ?: return "Enable Accessibility to run screen tasks."
        return when (val res = client.run(command)) {
            is LoopResult.SkillMatch -> {
                val replayer = SkillReplayer(
                    LocalSkillDb.get(ctx).skills(),
                    client,
                    AccessibilityDevice(ctx, accessibility),
                )
                val replayed = replayer.replayRemoteSkill(res.skill)
                if (replayed != null) formatLoopResult(replayed)
                else "Matched a saved skill, but could not replay it."
            }
            else -> formatLoopResult(res)
        }
    }

    private suspend fun handleHeavyTask(ctx: Context, response: JsonObject): String {
        val kind = (response["kind"] as? JsonPrimitive)?.contentOrNull
        val reply = (response["reply"] as? JsonPrimitive)?.contentOrNull ?: "Done."
        if (kind == "schedule") {
            val rawEvents = response["events"] as? JsonArray
            val mapped = rawEvents.orEmpty().mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val title = (o["title"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val start = (o["startTime"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val recurring = (o["isRecurring"] as? JsonPrimitive)?.booleanOrNull ?: false
                val day = (o["dayOfWeek"] as? JsonPrimitive)?.intOrNull
                val epoch = (o["date"] as? JsonPrimitive)?.contentOrNull
                    ?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() }
                ScheduleEvent(
                    title = title,
                    dayOfWeek = if (recurring) day else null,
                    epochDate = if (recurring) null else epoch,
                    startTime = start,
                    endTime = (o["endTime"] as? JsonPrimitive)?.contentOrNull,
                    location = (o["location"] as? JsonPrimitive)?.contentOrNull,
                    prepMinutes = (o["prepMinutes"] as? JsonPrimitive)?.intOrNull ?: 30,
                    isRecurring = recurring,
                    confidence = (o["confidence"] as? JsonPrimitive)?.floatOrNull ?: 0.85f,
                    source = "learned",
                )
            }
            if (mapped.isNotEmpty()) {
                ScheduleDb.get(ctx).events().saveParsed(mapped)
                AlarmScheduler(ctx).rescheduleAllUpcoming()
            }
        }
        return reply
    }

    private fun formatLoopResult(res: LoopResult): String = when (res) {
        is LoopResult.Done -> res.reply
        is LoopResult.AskUser -> res.question
        is LoopResult.Failed -> res.reason
        is LoopResult.SkillMatch -> "Matched a saved skill."
        LoopResult.Stopped -> "Stopped."
    }

    private fun buildLoopClient(ctx: Context, requireAccessibility: Boolean = true): AgentLoopClient? {
        val url = BuildConfig.AGENT_BASE_URL
        val secret = BuildConfig.AGENT_SHARED_SECRET
        if (!url.startsWith("https://") || secret.isBlank()) return null

        val accessibility = AgentAccessibility.instance
        if (requireAccessibility && accessibility == null) return null

        val device = if (accessibility != null) {
            AccessibilityDevice(ctx, accessibility)
        } else {
            NoOpLoopDevice
        }

        val guard = object : LoopGuard {
            override fun isBlocked(pkg: String): Boolean = SafetyGate.checkScreen(pkg) is Verdict.Block

            override suspend fun allowAction(pkg: String, node: JsonObject?, action: JsonObject): Boolean {
                val type = (action["type"] as? JsonPrimitive)?.contentOrNull
                val verdict = when {
                    type == "intent" -> {
                        val intent = action["intent"] as? JsonObject
                        SafetyGate.checkIntent(
                            (intent?.get("action") as? JsonPrimitive)?.contentOrNull,
                            (intent?.get("package") as? JsonPrimitive)?.contentOrNull,
                            (intent?.get("data") as? JsonPrimitive)?.contentOrNull,
                        )
                    }
                    node != null -> {
                        val box = node["box"] as? JsonArray
                        val screenNode = ScreenNode(
                            text = (node["text"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            desc = (node["desc"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            id = (node["id"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
                            click = (node["click"] as? JsonPrimitive)?.booleanOrNull ?: false,
                            left = (box?.getOrNull(0) as? JsonPrimitive)?.intOrNull ?: 0,
                            top = (box?.getOrNull(1) as? JsonPrimitive)?.intOrNull ?: 0,
                            right = (box?.getOrNull(2) as? JsonPrimitive)?.intOrNull ?: 0,
                            bottom = (box?.getOrNull(3) as? JsonPrimitive)?.intOrNull ?: 0,
                        )
                        SafetyGate.checkAction(pkg, screenNode)
                    }
                    else -> SafetyGate.checkScreen(pkg)
                }
                return SafetyGate.approve(ctx, verdict)
            }

            override fun allowShell(command: String): Boolean =
                SafetyGate.checkShell(command) == Verdict.Allow

            override fun showStop(onStop: () -> Unit) = SafetyGate.showStopOverlay(ctx, onStop)
            override fun hideStop() = SafetyGate.hideStopOverlay(ctx)
        }

        return AgentLoopClient(
            baseUrl = url,
            secret = secret,
            device = device,
            guard = guard,
            shell = { cmd -> ShizukuBridge.exec(cmd) },
            verify = { _, tree -> tree.isNotEmpty() },
        )
    }

    private object NoOpLoopDevice : com.user.agent.core.LoopDevice {
        override fun tree(): JsonArray = JsonArray(emptyList())
        override fun activePackage(): String? = null
        override fun screenSize(): Pair<Int, Int> = 0 to 0
        override fun screenshotScale(): Float = 1f
        override fun tap(x: Float, y: Float) = Unit
        override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) = Unit
        override fun type(text: String): Boolean = false
        override suspend fun screenshot(): String = ""
        override fun startIntent(action: String?, data: String?, pkg: String?): Boolean = false
    }

    companion object {
        private const val TAG = "AgentApplication"
        private val HEAVY_TASK_HINT = Regex(
            "(?i)\b(email|mail|draft|obsidian|note|notes|summarize|summarise|schedule|class|lab|lecture|alarm)\b"
        )
    }
}
