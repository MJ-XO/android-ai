package com.user.agent.core

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.net.Uri
import android.util.DisplayMetrics
import android.view.Display
import com.user.agent.system.AgentAccessibility
import java.io.IOException
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/*
 * UNIFIED WIRE CONTRACT (aligned with server/server.py & server/compiler.py):
 *
 * POST /step request:
 *   { goal, package, ui_tree:[...], history:[{action,result}], stall_count, escalate,
 *     screenshot_b64?: "<base64 jpeg>", screen?: {width, height}, use_skills: boolean }
 * POST /step response, one of:
 *   { "type": "skill", "skill_id", "name", "target_pkg", "steps", "slots", "reason" }
 *   { "type": "tap"|"type"|"swipe"|"shell"|"intent"|"need_screenshot"|"done"|"ask_user",
 *     "target_id"?, "target_desc"?, "target_text"?, "selector"?: {"id","desc","text"},
 *     "x"?, "y"?, "x2"?, "y2"? (real screen pixels unless coord_space == "image"),
 *     "text"?, "command"?, "package"?, "uri"?, "intent"?: {"action","data","package"}, "reason"? }
 * POST /task request: { prompt, now }
 * POST /device/sync request: { apps: {label: package}, screen: {width, height} }
 * POST /skills/report:
 *   { "trajectory": { goal, target_pkg, verified_success: true, steps: [...] } }
 *   or { skill_id, result: "success"|"fail" }
 * GET /skills/sync: { "skills": [ skill rows ] }
 */

/** What the loop needs from the phone. */
interface LoopDevice {
    fun tree(): JsonArray
    fun activePackage(): String?
    /** Real screen (width, height) in pixels. */
    fun screenSize(): Pair<Int, Int>
    /** Screen pixels per screenshot pixel, for the last screenshot. */
    fun screenshotScale(): Float
    fun tap(x: Float, y: Float)
    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float)
    /** Types into the field that has focus. */
    fun type(text: String): Boolean
    suspend fun screenshot(): String
    fun startIntent(action: String?, data: String?, pkg: String?): Boolean
}

/** What the loop needs from Step 10's SafetyGate. */
interface LoopGuard {
    /** True if this app must never be read or touched (banking, passwords, ...). */
    fun isBlocked(pkg: String): Boolean
    /** Shows the confirm overlay when needed. False = do not run. */
    suspend fun allowAction(pkg: String, node: JsonObject?, action: JsonObject): Boolean
    fun allowShell(command: String): Boolean
    fun showStop(onStop: () -> Unit)
    fun hideStop()
}

data class TrajectoryStep(
    val stateFingerprint: JsonObject,
    val selector: JsonObject?,
    val action: JsonObject,
)

sealed class LoopResult {
    data class Done(val reply: String, val trajectory: List<TrajectoryStep>) : LoopResult()
    data class AskUser(val question: String) : LoopResult()
    data class SkillMatch(val skill: JsonObject) : LoopResult()
    data class Failed(val reason: String) : LoopResult()
    object Stopped : LoopResult()
}

class AgentLoopClient(
    baseUrl: String,
    private val secret: String,
    private val device: LoopDevice,
    private val guard: LoopGuard,
    private val shell: suspend (String) -> String,
    /** Proves the goal really happened. Without proof nothing is learned. */
    private val verify: suspend (goal: String, tree: JsonArray) -> Boolean = { _, _ -> false },
    private val maxSteps: Int = 15,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build(),
) {
    private val base = baseUrl.trimEnd('/')
    private val busy = Mutex()
    @Volatile private var current: Deferred<LoopResult>? = null
    private var shotScale: Float? = null

    init {
        require(base.startsWith("https://")) { "Gateway URL must be https" }
    }

    fun stop() {
        current?.cancel()
    }

    suspend fun run(goal: String): LoopResult = guarded { loop(goal, maxSteps) }

    /** One step only, for Step 13 to repair a broken replay step. */
    suspend fun repairStep(goal: String): LoopResult = guarded { loop(goal, 1) }

    suspend fun runHeavyTask(prompt: String): JsonObject =
        post(
            "/task",
            buildJsonObject {
                put("prompt", JsonPrimitive(prompt))
                put("now", JsonPrimitive(OffsetDateTime.now().toString()))
            }
        )

    suspend fun syncDevice(payload: JsonObject): JsonObject = post("/device/sync", payload)

    /* Used by Step 13's replayer, so replay gets the same STOP button and safety checks. */

    internal suspend fun session(block: suspend () -> LoopResult): LoopResult = guarded(block)

    /** One cloud step. Only call inside [session]. */
    internal suspend fun repairInSession(goal: String): LoopResult = loop(goal, 1)

    /** Runs a saved action with no network. Only call inside [session]. Null = done. */
    internal suspend fun performSaved(action: JsonObject): LoopResult? {
        currentCoroutineContext().ensureActive()
        val pkg = device.activePackage() ?: return LoopResult.Failed("Cannot see the screen")
        if (guard.isBlocked(pkg)) return LoopResult.Failed("I don't act inside $pkg")
        shotScale = null
        val outcome = perform(pkg, action.str("type") ?: "", action)
        if (outcome.denied) return LoopResult.Failed(outcome.note)
        if (!outcome.ok) return LoopResult.Failed(NOT_DONE)
        delay(SETTLE_MS)
        return null
    }

    /** STOP overlay is up only while this runs. */
    private suspend fun guarded(block: suspend () -> LoopResult): LoopResult {
        if (!busy.tryLock()) return LoopResult.Failed("Another task is running")
        try {
            return coroutineScope {
                val task = async(Dispatchers.Default) { block() }
                current = task
                try {
                    withContext(Dispatchers.Main) { guard.showStop { task.cancel() } }
                    task.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive() // caller cancelled: rethrow
                    LoopResult.Stopped
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return LoopResult.Failed(
                if (e.javaClass.simpleName == "SecureWindowException") "Secure screen. I stopped."
                else e.message ?: e.javaClass.simpleName
            )
        } finally {
            current = null
            try {
                // Must still run when the caller was cancelled.
                withContext(NonCancellable + Dispatchers.Main) { guard.hideStop() }
            } finally {
                busy.unlock()
            }
        }
    }

    private suspend fun loop(goal: String, limit: Int): LoopResult {
        val history = ArrayDeque<JsonObject>()
        val trajectory = mutableListOf<TrajectoryStep>()
        var replayable = true
        var lastScreen: String? = null
        var stalls = 0

        repeat(limit) {
            currentCoroutineContext().ensureActive()
            val pkg = device.activePackage() ?: return LoopResult.Failed("Cannot see the screen")
            // Check before reading, so blocked screens never leave the phone.
            if (guard.isBlocked(pkg)) return LoopResult.Failed("I don't act inside $pkg")
            val tree = device.tree()

            val screen = "$pkg|$tree"
            stalls = if (screen == lastScreen) stalls + 1 else 0
            lastScreen = screen
            if (stalls >= MAX_STALLS) return LoopResult.Failed("Screen is stuck")

            var action = requestStep(goal, pkg, tree, history, stalls, tree.isEmpty(), limit == 1)
            if (action.str("type") == "need_screenshot" && tree.isNotEmpty()) {
                action = requestStep(goal, pkg, tree, history, stalls, true, limit == 1)
            }
            if (action.str("type") == "skill") return LoopResult.SkillMatch(action)
            (action["skill"] as? JsonObject)?.let { return LoopResult.SkillMatch(it) }

            val type = action.str("type") ?: return LoopResult.Failed("Bad server reply")
            when (type) {
                "done" -> {
                    val finalTree = device.tree()
                    if (replayable && trajectory.isNotEmpty() && verify(goal, finalTree)) {
                        val targetPkg = trajectory.lastOrNull()?.stateFingerprint?.str("package")
                            ?: device.activePackage()
                            ?: pkg
                        report(goal, targetPkg, trajectory)
                    }
                    val msg = action.str("text") ?: action.str("reason") ?: "Done"
                    return LoopResult.Done(msg, trajectory.toList())
                }
                "ask_user" -> {
                    val question = action.str("text") ?: action.str("reason") ?: "I need more detail"
                    return LoopResult.AskUser(question)
                }
                "need_screenshot" -> remember(history, action, "screenshot already sent")
                else -> {
                    val outcome = perform(pkg, type, action)
                    remember(history, action, outcome.note)
                    if (outcome.denied) return LoopResult.Failed(outcome.note)
                    if (outcome.ok) {
                        // A coordinate-only step cannot be replayed safely.
                        if (type == "tap" && outcome.selector == null || type == "swipe") {
                            replayable = false
                        }
                        trajectory.add(
                            TrajectoryStep(
                                fingerprint(pkg, tree),
                                outcome.selector,
                                normalizeForCompiler(type, action),
                            )
                        )
                    }
                    delay(SETTLE_MS)
                }
            }
        }
        // A repair asks for exactly one step, so one good action is success.
        if (limit == 1 && trajectory.isNotEmpty()) return LoopResult.Done("Step done", trajectory.toList())
        return LoopResult.Failed(NOT_DONE)
    }

    private suspend fun requestStep(
        goal: String,
        pkg: String,
        tree: JsonArray,
        history: List<JsonObject>,
        stalls: Int,
        withImage: Boolean,
        repairing: Boolean,
    ): JsonObject {
        val image = if (withImage) device.screenshot() else null
        shotScale = if (image != null) device.screenshotScale() else null
        val (width, height) = device.screenSize()
        return post("/step", buildJsonObject {
            put("goal", JsonPrimitive(goal))
            put("package", JsonPrimitive(pkg))
            put("ui_tree", tree)
            put("history", buildJsonArray { history.forEach { add(it) } })
            put("stall_count", JsonPrimitive(stalls))
            put("escalate", JsonPrimitive(stalls >= 2))
            put("use_skills", JsonPrimitive(!repairing))
            if (width > 0 && height > 0) {
                put("screen", buildJsonObject {
                    put("width", JsonPrimitive(width))
                    put("height", JsonPrimitive(height))
                })
            }
            if (image != null) put("screenshot_b64", JsonPrimitive(image))
        })
    }

    private class Outcome(
        val ok: Boolean,
        val note: String,
        val selector: JsonObject? = null,
        val denied: Boolean = false,
    )

    private fun extractSelector(action: JsonObject): JsonObject? {
        (action["selector"] as? JsonObject)?.let { return it }
        val id = action.str("target_id")
        val desc = action.str("target_desc")
        val text = action.str("target_text")
        if (id == null && desc == null && text == null) return null
        return buildJsonObject {
            if (id != null) put("id", JsonPrimitive(id))
            if (desc != null) put("desc", JsonPrimitive(desc))
            if (text != null) put("text", JsonPrimitive(text))
        }
    }

    private fun extractIntent(action: JsonObject): JsonObject? {
        (action["intent"] as? JsonObject)?.let { return it }
        val pkg = action.str("package")
        val uri = action.str("uri") ?: action.str("data")
        val act = action.str("action")
        if (pkg == null && uri == null && act == null) return null
        return buildJsonObject {
            if (act != null) put("action", JsonPrimitive(act))
            if (uri != null) put("data", JsonPrimitive(uri))
            if (pkg != null) put("package", JsonPrimitive(pkg))
        }
    }

    private fun normalizeForCompiler(type: String, action: JsonObject): JsonObject = buildJsonObject {
        put("type", JsonPrimitive(type))
        when (type) {
            "type" -> action.str("text")?.let { put("text", JsonPrimitive(it)) }
            "shell" -> (action.str("command") ?: action.str("text"))?.let {
                put("command", JsonPrimitive(it))
            }
            "intent" -> {
                val spec = extractIntent(action)
                spec?.str("package")?.let { put("package", JsonPrimitive(it)) }
                (spec?.str("data") ?: spec?.str("uri"))?.let { put("uri", JsonPrimitive(it)) }
            }
            "swipe" -> {
                for (k in listOf("x", "y", "x2", "y2")) {
                    (action[k] as? JsonPrimitive)?.intOrNull?.let { put(k, JsonPrimitive(it)) }
                }
            }
        }
    }

    private suspend fun perform(seenPkg: String, type: String, action: JsonObject): Outcome {
        val wanted = extractSelector(action)
        // server.py returns real screen pixels; only scale if explicitly tagged "image".
        val scale = if (action.str("coord_space") == "image") shotScale ?: 1f else 1f
        fun coord(name: String) = (action[name] as? JsonPrimitive)?.floatOrNull?.times(scale)

        /* Finds the target on the screen as it is right now. */
        fun target(): JsonObject? {
            val tree = device.tree()
            if (wanted != null) return findBySelector(tree, wanted)
            val x = coord("x") ?: return null
            val y = coord("y") ?: return null
            return findAt(tree, x, y)
        }

        val node = if (type == "tap" || type == "type") target() else null
        val guardAction = if (type == "intent" && action["intent"] == null) {
            buildJsonObject {
                put("type", JsonPrimitive("intent"))
                extractIntent(action)?.let { put("intent", it) }
            }
        } else {
            action
        }
        if (!guard.allowAction(seenPkg, node?.let { withInnerText(device.tree(), it) }, guardAction)) {
            return Outcome(false, "Not allowed", denied = true)
        }
        // Model call and confirm dialog take time. The screen may have moved.
        currentCoroutineContext().ensureActive()
        if (device.activePackage() != seenPkg) return Outcome(false, "Screen changed, not run")
        val fresh = if (node != null) target() else null
        if (node != null && (fresh == null || label(fresh) != label(node))) {
            return Outcome(false, "Target changed, not run")
        }
        val selector = fresh?.let { selectorOf(it) }

        return when (type) {
            "tap" -> {
                val center = fresh?.let { center(it) }
                val x = center?.first ?: coord("x")
                val y = center?.second ?: coord("y")
                when {
                    wanted != null && fresh == null -> Outcome(false, "Selector not found")
                    x == null || y == null -> Outcome(false, "No tap target")
                    else -> {
                        device.tap(x, y)
                        Outcome(true, "tapped", selector)
                    }
                }
            }
            "type" -> {
                val text = action.str("text") ?: return Outcome(false, "No text given")
                if (wanted != null && fresh == null) return Outcome(false, "Selector not found")
                val spot = fresh?.let { center(it) }
                if (spot != null) {
                    device.tap(spot.first, spot.second) // give the field focus
                    delay(FOCUS_MS)
                    if (device.activePackage() != seenPkg) {
                        return Outcome(false, "Screen changed, not typed")
                    }
                }
                if (device.type(text)) Outcome(true, "typed", selector)
                else Outcome(false, "Could not type")
            }
            "swipe" -> {
                val x = coord("x")
                val y = coord("y")
                val x2 = coord("x2")
                val y2 = coord("y2")
                if (x == null || y == null || x2 == null || y2 == null) {
                    Outcome(false, "Swipe needs x, y, x2, y2")
                } else {
                    device.swipe(x, y, x2, y2)
                    Outcome(true, "swiped")
                }
            }
            "shell" -> {
                val cmd = action.str("command") ?: action.str("text") ?: return Outcome(false, "No command")
                // "input tap" would skip the label checks above.
                if (INPUT_CMD.containsMatchIn(cmd) || !guard.allowShell(cmd)) {
                    Outcome(false, "Command blocked", denied = true)
                } else {
                    val result = shell(cmd)
                    Outcome(result.lineSequence().firstOrNull() == "exit=0", result.take(500))
                }
            }
            "intent" -> {
                val spec = extractIntent(action) ?: return Outcome(false, "No intent")
                val pkg = spec.str("package")
                if (pkg != null && guard.isBlocked(pkg)) {
                    Outcome(false, "App is blocked", denied = true)
                } else {
                    val ok = withContext(Dispatchers.Main) {
                        device.startIntent(spec.str("action"), spec.str("data") ?: spec.str("uri"), pkg)
                    }
                    Outcome(ok, if (ok) "started" else "Could not start")
                }
            }
            else -> Outcome(false, "Unknown action $type")
        }
    }

    private fun remember(history: ArrayDeque<JsonObject>, action: JsonObject, result: String) {
        history.addLast(buildJsonObject {
            put("action", action)
            put("result", JsonPrimitive(result))
        })
        if (history.size > HISTORY) history.removeFirst()
    }

    private suspend fun report(goal: String, targetPkg: String, steps: List<TrajectoryStep>) {
        val body = buildJsonObject {
            put("trajectory", buildJsonObject {
                put("goal", JsonPrimitive(goal))
                put("target_pkg", JsonPrimitive(targetPkg))
                put("verified_success", JsonPrimitive(true))
                put("steps", buildJsonArray {
                    steps.forEach { step ->
                        add(buildJsonObject {
                            put("state_fingerprint", step.stateFingerprint)
                            put("selector", step.selector ?: JsonNull)
                            put("action", step.action)
                        })
                    }
                })
            })
        }
        try {
            post("/skills/report", body)
        } catch (e: IOException) {
            // Learning is optional. The task itself already worked.
        }
    }

    private fun request(path: String) = Request.Builder()
        .url(base + path)
        .header("Authorization", "Bearer $secret")

    internal suspend fun post(path: String, body: JsonObject): JsonObject =
        send(
            request(path)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
        ) as? JsonObject ?: throw IOException("Bad server reply")

    internal suspend fun get(path: String): JsonElement = send(request(path).get().build())

    private suspend fun send(request: Request): JsonElement {
        return suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() } // STOP also kills the request
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val json = response.use {
                            if (!it.isSuccessful) throw IOException("Server error ${it.code}")
                            Json.parseToJsonElement(it.body!!.string())
                        }
                        cont.resume(json)
                    } catch (e: Exception) {
                        cont.resumeWithException(e)
                    }
                }
            })
        }
    }

    companion object {
        /** One action did not work, but trying again is allowed. */
        internal const val NOT_DONE = "Step limit reached"
        private const val MAX_STALLS = 5
        private const val HISTORY = 10
        private const val SETTLE_MS = 700L
        private const val FOCUS_MS = 300L
        private val INPUT_CMD = Regex("(?<![\\w-])input(?![\\w-])")
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

private fun label(node: JsonObject) = listOf(node.str("id"), node.str("text"), node.str("desc"))

private fun box(node: JsonObject): List<Float>? =
    (node["box"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.floatOrNull }
        ?.takeIf { it.size == 4 }

private fun center(node: JsonObject): Pair<Float, Float>? =
    box(node)?.let { (l, t, r, b) -> (l + r) / 2 to (t + b) / 2 }

/** Order: id, then desc, then text. A repeated id is narrowed by the others. */
internal fun findBySelector(tree: JsonArray, selector: JsonObject): JsonObject? {
    val nodes = tree.filterIsInstance<JsonObject>()
    for (key in listOf("id", "desc", "text")) {
        val value = selector.str(key) ?: continue
        var hits = nodes.filter { it.str(key) == value }
        if (hits.isEmpty()) continue
        for (other in listOf("desc", "text")) {
            val extra = selector.str(other) ?: continue
            hits = hits.filter { it.str(other) == extra }.ifEmpty { hits }
        }
        return hits.singleOrNull() // still unclear: do not guess
    }
    return null
}

/** Smallest node under the point, so the gate can read its label. */
private fun findAt(tree: JsonArray, x: Float, y: Float): JsonObject? =
    tree.filterIsInstance<JsonObject>()
        .mapNotNull { node -> box(node)?.let { node to it } }
        .filter { (_, b) -> x >= b[0] && x <= b[2] && y >= b[1] && y <= b[3] }
        .minByOrNull { (_, b) -> (b[2] - b[0]) * (b[3] - b[1]) }
        ?.first

/** A clickable row often keeps its "Pay" label in a child. Show that to the gate too. */
private fun withInnerText(tree: JsonArray, node: JsonObject): JsonObject {
    val outer = box(node) ?: return node
    val words = tree.filterIsInstance<JsonObject>()
        .filter { other ->
            val b = box(other)
            b != null && b[0] >= outer[0] && b[1] >= outer[1] && b[2] <= outer[2] && b[3] <= outer[3]
        }
        .flatMap { listOfNotNull(it.str("text"), it.str("desc")) }
    val text = (listOfNotNull(node.str("text")) + words).distinct().joinToString(" ")
    return JsonObject(node + ("text" to JsonPrimitive(text)))
}

private fun selectorOf(node: JsonObject): JsonObject? {
    val parts = listOf("id", "desc", "text").mapNotNull { k -> node.str(k)?.let { k to it } }
    if (parts.isEmpty()) return null
    return buildJsonObject { parts.forEach { (k, v) -> put(k, JsonPrimitive(v)) } }
}

private fun fingerprint(pkg: String, tree: JsonArray): JsonObject {
    val anchors = tree.filterIsInstance<JsonObject>()
        .mapNotNull { it.str("id") ?: it.str("text") }
        .distinct()
        .take(3)
    return buildJsonObject {
        put("package", JsonPrimitive(pkg))
        put("anchors", buildJsonArray { anchors.forEach { add(JsonPrimitive(it)) } })
    }
}

/** Real phone, on top of Step 02. */
class AccessibilityDevice(
    private val context: Context,
    private val service: AgentAccessibility,
) : LoopDevice {
    override fun tree(): JsonArray =
        Json.parseToJsonElement(service.dumpTreeJson().toString()) as JsonArray

    override fun activePackage(): String? = service.getActivePackage()

    override fun screenSize(): Pair<Int, Int> {
        val metrics = DisplayMetrics()
        val displays = context.getSystemService(DisplayManager::class.java)
        @Suppress("DEPRECATION")
        displays?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    override fun screenshotScale(): Float = service.lastScreenshotScale

    override fun tap(x: Float, y: Float) {
        service.tap(x, y)
    }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        service.swipe(x1, y1, x2, y2)
    }

    override fun type(text: String): Boolean = service.typeText(text)

    override suspend fun screenshot(): String = withTimeout(10_000) {
        suspendCancellableCoroutine { cont ->
            service.captureScreenshotBase64 { result ->
                result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
            }
        }
    }

    override fun startIntent(action: String?, data: String?, pkg: String?): Boolean = try {
        val intent = if (action == null && data == null && pkg != null) {
            context.packageManager.getLaunchIntentForPackage(pkg)
        } else {
            Intent(action ?: Intent.ACTION_VIEW).apply {
                data?.let { setData(Uri.parse(it)) }
                setPackage(pkg)
            }
        }
        if (intent == null) false else {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }
    } catch (e: RuntimeException) {
        false // no app for it, or not permitted
    }
}
