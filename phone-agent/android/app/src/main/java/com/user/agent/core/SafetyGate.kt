package com.user.agent.core

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import kotlin.coroutines.resume
import kotlin.math.abs

// RULES-START (plain Kotlin, so it can be unit tested without a phone)

sealed class Verdict {
    object Allow : Verdict()
    data class Confirm(val reason: String) : Verdict()
    data class Block(val reason: String) : Verdict()
}

/** One node from AgentAccessibility.dumpTreeJson(). */
data class ScreenNode(
    val text: String = "",
    val desc: String = "",
    val id: String = "",
    val click: Boolean = false,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0
) {
    val area: Long get() = (right - left).toLong() * (bottom - top)
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
    fun contains(o: ScreenNode) =
        o.left >= left && o.top >= top && o.right <= right && o.bottom <= bottom
}

object SafetyRules {
    private val BLOCKED_PACKAGES = setOf(
        // UPI and payments
        "com.google.android.apps.nbu.paisa.user", "com.google.android.apps.walletnfcrel",
        "com.phonepe.app", "net.one97.paytm", "in.org.npci.upiapp",
        "com.dreamplug.androidapp", "com.paypal.android.p2pmobile",
        // Banks
        "com.sbi.lotusintouch", "com.sbi.SBIFreedomPlus", "com.snapwork.hdfc",
        "com.hdfcbank.android.now", "com.csam.icici.bank.imobile", "com.axis.mobile",
        "com.msf.kbank.mobile", "com.bankofbaroda.mconnect", "com.Version1",
        // Password managers and authenticators
        "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.onepassword.android",
        "com.lastpass.lpandroid", "com.dashlane", "keepass2android.keepass2android",
        "com.kunzisoft.keepass.free", "proton.android.pass",
        "com.google.android.apps.authenticator2", "com.azure.authenticator",
        // Settings, permission and install screens
        "com.android.settings", "com.android.permissioncontroller",
        "com.google.android.permissioncontroller", "com.android.packageinstaller",
        "com.google.android.packageinstaller", "moe.shizuku.privileged.api",
        // The agent itself, so it can never change its own setup
        "com.user.agent"
    )

    // Catches banking apps that are not in the list above.
    private val BLOCKED_NAME = Regex("(?i)(bank|upi|wallet|password|keepass|authenticator)")

    private val DANGEROUS = Regex(
        "(?i)\\b(pay|send|transfer|delete|uninstall|reset|confirm|format|" +
            "buy|purchase|erase|remove|checkout|place order)\\b"
    )

    // Shell commands that run without asking. The WHOLE command must match.
    private val SAFE_SHELL = listOf(
        "svc (wifi|data) (enable|disable)",
        "cmd connectivity airplane-mode (enable|disable)",
        "am force-stop [A-Za-z0-9_.]+",
        "cmd media_session volume( --stream \\d+)? --set \\d+",
        "id"
    ).map { Regex(it) }

    private val BLOCKED_SHELL = listOf(
        "\\brm\\b.*\\s(-[a-z]*[rf]|--recursive|--force)",
        "\\b(pm|cmd\\s+package)\\b.*\\b(uninstall|clear|disable|disable-user|hide|suspend)\\b",
        "\\bsettings\\b.*\\b(put|delete)\\b.*\\b(development_settings_enabled|adb_enabled|" +
            "enabled_accessibility_services|accessibility_enabled)\\b",
        "\\b(reboot|mkfs\\S*|wipe|recovery|su)\\b",
        "\\bdd\\b.*\\b(if|of)=",
        "\\bfactory_?reset\\b",
        // Would tap or type without the checks in this file.
        "(^|[;&|(]\\s*|/)input\\s",
        "\\bsendevent\\b"
    ).map { Regex(it) }

    fun checkScreen(pkg: String?): Verdict = when {
        pkg.isNullOrBlank() -> Verdict.Block("Cannot tell which app is open")
        pkg in BLOCKED_PACKAGES || BLOCKED_NAME.containsMatchIn(pkg) ->
            Verdict.Block("Protected app: $pkg")
        else -> Verdict.Allow
    }

    private fun checkLabels(nodes: List<ScreenNode>): Verdict {
        for (node in nodes) {
            // Ids like "btn_delete" count too.
            val idWords = node.id.substringAfterLast('/').replace('_', ' ')
            val hit = listOf(node.text, node.desc, idWords).firstOrNull { DANGEROUS.containsMatchIn(it) }
            if (hit != null) return Verdict.Confirm("Press \"$hit\"?")
        }
        return Verdict.Allow
    }

    /** Check a chosen node. Also reads the labels drawn inside it. */
    fun checkNode(pkg: String?, target: ScreenNode, tree: List<ScreenNode> = emptyList()): Verdict {
        val screen = checkScreen(pkg)
        if (screen != Verdict.Allow) return screen
        return checkLabels(listOf(target) + tree.filter { target.contains(it) })
    }

    /** Check a raw screen point, for taps and swipe starts. */
    fun checkPoint(pkg: String?, x: Int, y: Int, tree: List<ScreenNode>): Verdict {
        val screen = checkScreen(pkg)
        if (screen != Verdict.Allow) return screen
        val under = tree.filter { it.contains(x, y) }
        val target = under.filter { it.click }.minByOrNull { it.area }
            ?: under.minByOrNull { it.area }
            ?: return Verdict.Confirm("Tap an unlabelled spot at $x, $y?")
        return checkNode(pkg, target, tree)
    }

    fun checkShell(command: String): Verdict {
        // Quotes and backslashes can hide a word, so drop them before matching.
        val plain = command.lowercase().filterNot { it == '\'' || it == '"' || it == '\\' }
        if (BLOCKED_SHELL.any { it.containsMatchIn(plain) }) {
            return Verdict.Block("Destructive command")
        }
        val trimmed = command.trim()
        if (trimmed.startsWith("am force-stop ")) {
            val screen = checkScreen(trimmed.substringAfterLast(' '))
            if (screen != Verdict.Allow) return screen
        }
        return if (SAFE_SHELL.any { it.matches(trimmed) }) Verdict.Allow
        else Verdict.Confirm("Run command: $trimmed")
    }

    fun checkIntent(action: String?, targetPackage: String?, data: String?): Verdict {
        if (targetPackage != null) {
            val screen = checkScreen(targetPackage)
            if (screen != Verdict.Allow) return screen
        }
        val link = data.orEmpty().lowercase()
        return when {
            link.startsWith("upi:") -> Verdict.Block("Payment link")
            action == "android.intent.action.VIEW" &&
                (link.startsWith("https:") || link.startsWith("geo:")) -> Verdict.Allow
            action == "android.intent.action.MAIN" && link.isEmpty() -> Verdict.Allow
            else -> Verdict.Confirm("Start $action $link".trim())
        }
    }
}

// RULES-END

/**
 * Every gesture, shell command and intent chosen by the model must pass through here first.
 * Usage: if (SafetyGate.approve(context, SafetyGate.checkShell(cmd))) run(cmd)
 */
object SafetyGate {
    private const val CONFIRM_TIMEOUT_MS = 30_000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var loop: Job? = null
    @Volatile private var confirming = false

    val isRunning: Boolean get() = loop?.isActive == true

    // ---------- Checks ----------

    fun parseTree(tree: JSONArray): List<ScreenNode> = List(tree.length()) { i ->
        val n = tree.getJSONObject(i)
        val box = n.getJSONArray("box")
        ScreenNode(
            n.optString("text"), n.optString("desc"), n.optString("id"), n.optBoolean("click"),
            box.getInt(0), box.getInt(1), box.getInt(2), box.getInt(3)
        )
    }

    /** Use before reading or photographing a screen that will be sent to the server. */
    fun checkScreen(pkg: String?): Verdict = SafetyRules.checkScreen(pkg)

    fun checkAction(pkg: String?, target: ScreenNode, tree: List<ScreenNode> = emptyList()) =
        whenFree { SafetyRules.checkNode(pkg, target, tree) }

    fun checkPoint(pkg: String?, x: Float, y: Float, tree: List<ScreenNode>) =
        whenFree { SafetyRules.checkPoint(pkg, x.toInt(), y.toInt(), tree) }

    fun checkShell(command: String) = whenFree { SafetyRules.checkShell(command) }

    fun checkIntent(action: String?, targetPackage: String?, data: String?) =
        whenFree { SafetyRules.checkIntent(action, targetPackage, data) }

    // Nothing may act while a question is on screen, or the agent could answer it itself.
    private inline fun whenFree(check: () -> Verdict): Verdict =
        if (confirming) Verdict.Block("Waiting for the user") else check()

    // ---------- Loop and STOP button ----------

    /**
     * Runs an autonomous loop with the STOP button on top. Call on the main thread.
     * Returns null (and runs nothing) if a loop is already running or STOP cannot be shown.
     */
    fun startLoop(context: Context, scope: CoroutineScope, block: suspend CoroutineScope.() -> Unit): Job? {
        val app = context.applicationContext
        if (isRunning || !Settings.canDrawOverlays(app)) return null

        val job = scope.launch(Dispatchers.Main, CoroutineStart.LAZY, block)
        val button = stopButton(app) { job.cancel() }
        val windows = app.getSystemService(WindowManager::class.java)
        try {
            windows.addView(button, button.tag as WindowManager.LayoutParams)
        } catch (e: RuntimeException) {
            job.cancel()
            return null
        }
        loop = job
        job.invokeOnCompletion {
            main.post { runCatching { windows.removeView(button) } }
        }
        job.start()
        return job
    }

    @Volatile private var externalStopView: View? = null

    /** Shows the draggable red STOP button for an externally managed loop (e.g. AgentLoopClient). */
    fun showStopOverlay(context: Context, onStop: () -> Unit) {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return
        main.post {
            val windows = app.getSystemService(WindowManager::class.java)
            externalStopView?.let { runCatching { windows.removeView(it) } }
            val btn = stopButton(app) {
                onStop()
                hideStopOverlay(app)
            }
            val added = runCatching {
                windows.addView(btn, btn.tag as WindowManager.LayoutParams)
                true
            }.getOrDefault(false)
            if (added) externalStopView = btn
        }
    }

    /** Removes the standalone STOP button shown by [showStopOverlay]. */
    fun hideStopOverlay(context: Context) {
        val app = context.applicationContext
        main.post {
            val view = externalStopView ?: return@post
            externalStopView = null
            val windows = app.getSystemService(WindowManager::class.java)
            runCatching { windows.removeView(view) }
        }
    }

    fun stop() {
        loop?.cancel()
    }

    /** Call when a screenshot fails with SecureWindowException. */
    fun onSecureWindow() = stop()

    // ---------- Asking the user ----------

    /** True only if the action may run now. Confirm shows "Allow Once" / "Cancel". */
    suspend fun approve(context: Context, verdict: Verdict): Boolean = when (verdict) {
        is Verdict.Allow -> true
        is Verdict.Block -> false
        is Verdict.Confirm -> ask(context.applicationContext, verdict.reason)
    }

    // No answer within 30 seconds means Cancel.
    private suspend fun ask(app: Context, reason: String): Boolean = withContext(Dispatchers.Main) {
        if (confirming || !Settings.canDrawOverlays(app)) return@withContext false
        confirming = true
        val windows = app.getSystemService(WindowManager::class.java)
        var panel: View? = null
        try {
            withTimeoutOrNull(CONFIRM_TIMEOUT_MS) {
                suspendCancellableCoroutine<Boolean> { waiting ->
                    var answered = false
                    fun answer(ok: Boolean) {
                        if (answered) return
                        answered = true
                        waiting.resume(ok)
                    }
                    val view = confirmPanel(app, reason, ::answer)
                    windows.addView(view, overlayParams(WindowManager.LayoutParams.MATCH_PARENT, Gravity.BOTTOM))
                    panel = view
                }
            } ?: false
        } catch (e: WindowManager.BadTokenException) {
            false
        } finally {
            panel?.let { runCatching { windows.removeView(it) } }
            confirming = false
        }
    }

    private fun confirmPanel(app: Context, reason: String, answer: (Boolean) -> Unit): View {
        val pad = (16 * app.resources.displayMetrics.density).toInt()
        val message = TextView(app).apply {
            text = reason
            textSize = 18f
            setTextColor(Color.BLACK)
        }
        // Long text scrolls, so the buttons stay on screen.
        val scroll = ScrollView(app).apply { addView(message) }
        fun button(label: String, ok: Boolean) = Button(app).apply {
            text = label
            // Ignore touches if another window is covering the button.
            filterTouchesWhenObscured = true
            setOnClickListener { answer(ok) }
        }
        return LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(pad, pad, pad, pad * 3)
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, pad * 10))
            addView(button("Allow Once", true))
            addView(button("Cancel", false))
        }
    }

    private fun overlayParams(width: Int, place: Int) = WindowManager.LayoutParams(
        width,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = place }

    /** Draggable red button. Its window position is kept in the view's tag. */
    private fun stopButton(app: Context, onStop: () -> Unit): Button {
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START)
        params.y = (120 * app.resources.displayMetrics.density).toInt()
        val windows = app.getSystemService(WindowManager::class.java)
        val slop = ViewConfiguration.get(app).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false

        return Button(app).apply {
            text = "STOP"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.RED)
            tag = params
            setOnClickListener { onStop() }
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startX = params.x
                        startY = params.y
                        dragged = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (abs(dx) > slop || abs(dy) > slop) dragged = true
                        if (dragged) {
                            params.x = startX + dx.toInt()
                            params.y = startY + dy.toInt()
                            windows.updateViewLayout(view, params)
                        }
                    }
                    MotionEvent.ACTION_UP -> if (!dragged) view.performClick()
                }
                true
            }
        }
    }
}
