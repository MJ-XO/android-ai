package com.user.agent.system

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.user.agent.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** The screen is protected. SafetyGate must stop autonomous actions. */
class SecureWindowException : Exception("Secure window: screenshot not allowed")

/** Any other screenshot failure. [code] is Android's error code, or -1. */
class ScreenshotException(val code: Int, cause: Throwable? = null) :
    Exception("Screenshot failed (code $code)", cause)

/** Eyes and hands of the agent: reads the screen, taps, swipes, types, takes pictures. */
class AgentAccessibility : AccessibilityService() {

    private val imageWorker = Executors.newSingleThreadExecutor()
    private var debugReceiver: BroadcastReceiver? = null

    /**
     * Multiply a point on the last screenshot by this to get a point on the real screen.
     * Set before the screenshot result is delivered.
     */
    @Volatile
    var lastScreenshotScale: Float = 1f
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (BuildConfig.DEBUG) registerDebugCommands()
        Log.i(TAG, "Connected")
    }

    // The agent reads the screen when it needs to, so events are ignored.
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        cleanUp()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanUp()
        imageWorker.shutdown()
        super.onDestroy()
    }

    private fun cleanUp() {
        if (instance === this) instance = null
        debugReceiver?.let { unregisterReceiver(it) }
        debugReceiver = null
    }

    // ---------- Eyes ----------

    fun getActivePackage(): String? = rootInActiveWindow?.packageName?.toString()

    /** Useful parts of the active window, top to bottom. Empty if nothing can be read. */
    fun dumpTreeJson(): JSONArray {
        val out = JSONArray()
        rootInActiveWindow?.let { walk(it, 0, out) }
        return out
    }

    private fun walk(node: AccessibilityNodeInfo, depth: Int, out: JSONArray) {
        if (depth > MAX_DEPTH || out.length() >= MAX_NODES) return

        // Password contents never leave the phone.
        val text = if (node.isPassword) "" else node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val id = node.viewIdResourceName.orEmpty()
        val useful = text.isNotEmpty() || desc.isNotEmpty() || id.isNotEmpty() ||
            node.isClickable || node.isEditable
        val rect = Rect().also { node.getBoundsInScreen(it) }

        // Hidden nodes (for example, the next tab's page) cannot be tapped.
        if (useful && !rect.isEmpty && node.isVisibleToUser) {
            out.put(
                JSONObject()
                    .put("id", id)
                    .put("text", text.take(MAX_TEXT))
                    .put("desc", desc.take(MAX_TEXT))
                    .put("cls", node.className?.toString().orEmpty().substringAfterLast('.'))
                    .put("click", node.isClickable)
                    .put("edit", node.isEditable)
                    .put("box", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
            )
        }

        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { walk(it, depth + 1, out) }
        }
    }

    // ---------- Hands ----------
    // Callers must pass SafetyGate (Step 10) before using these.

    /** [onDone] gets true if the gesture finished. */
    fun tap(x: Float, y: Float, onDone: (Boolean) -> Unit = {}) {
        if (x < 0 || y < 0) return onDone(false)
        val path = Path().apply { moveTo(x, y) }
        gesture(path, TAP_MS, onDone)
    }

    fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 300,
        onDone: (Boolean) -> Unit = {}
    ) {
        if (minOf(x1, y1, x2, y2) < 0) return onDone(false)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        gesture(path, durationMs.coerceIn(1, GestureDescription.getMaxGestureDuration()), onDone)
    }

    private fun gesture(path: Path, durationMs: Long, onDone: (Boolean) -> Unit) {
        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
            .build()
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = onDone(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = onDone(false)
        }
        if (!dispatchGesture(description, callback, null)) onDone(false)
    }

    /**
     * Replaces the text of an input box. With [box] (from dumpTreeJson) it uses that box,
     * otherwise the box that has the cursor. Returns false if there is no such box.
     */
    fun typeText(value: String, box: Rect? = null): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = if (box != null) {
            findEditable(root, box, 0)
        } else {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        } ?: return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditable(node: AccessibilityNodeInfo, box: Rect, depth: Int): AccessibilityNodeInfo? {
        if (depth > MAX_DEPTH) return null
        if (node.isEditable && node.isVisibleToUser) {
            val rect = Rect().also { node.getBoundsInScreen(it) }
            if (rect == box) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findEditable(child, box, depth + 1)?.let { return it }
        }
        return null
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    // ---------- Screenshot ----------

    /**
     * Gives a JPEG (at most 720 px wide) as Base64. [onResult] runs on the main thread.
     * Android 14+ reports protected screens as SecureWindowException. Older versions cannot;
     * they just blacken the protected part, so SafetyGate's blocklist must cover those apps.
     * Android also refuses screenshots taken less than about a third of a second apart.
     */
    fun captureScreenshotBase64(onResult: (Result<String>) -> Unit) {
        mainExecutor.execute {
            try {
                val windowId = rootInActiveWindow?.windowId
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && windowId != null) {
                    checkSecureThenCapture(windowId, onResult)
                } else {
                    captureDisplay(onResult)
                }
            } catch (e: Exception) {
                onResult(Result.failure(ScreenshotException(-1, e)))
            }
        }
    }

    /** Test shot of the active window only, to learn whether it is protected. */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun checkSecureThenCapture(windowId: Int, onResult: (Result<String>) -> Unit) {
        takeScreenshotOfWindow(windowId, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(res: ScreenshotResult) {
                res.hardwareBuffer.close()
                try {
                    captureDisplay(onResult)
                } catch (e: Exception) {
                    onResult(Result.failure(ScreenshotException(-1, e)))
                }
            }

            // If the check itself fails, take no picture at all.
            override fun onFailure(errorCode: Int) = onResult(Result.failure(toError(errorCode)))
        })
    }

    private fun captureDisplay(onResult: (Result<String>) -> Unit) {
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(res: ScreenshotResult) {
                // Shrinking and compressing are slow, so do them off the main thread.
                try {
                    imageWorker.execute {
                        val result = runCatching { encode(res) }
                        mainExecutor.execute { onResult(result) }
                    }
                } catch (e: Exception) {
                    res.hardwareBuffer.close()
                    onResult(Result.failure(ScreenshotException(-1, e)))
                }
            }

            override fun onFailure(errorCode: Int) = onResult(Result.failure(toError(errorCode)))
        })
    }

    private fun toError(code: Int): Exception =
        if (code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) SecureWindowException()
        else ScreenshotException(code)

    private fun encode(res: ScreenshotResult): String {
        try {
            val hardware = Bitmap.wrapHardwareBuffer(res.hardwareBuffer, res.colorSpace)
                ?: throw ScreenshotException(-1)
            val full = hardware.copy(Bitmap.Config.ARGB_8888, false)
            hardware.recycle()
            if (full == null) throw ScreenshotException(-1)

            val small = if (full.width > MAX_WIDTH) {
                val height = (full.height * MAX_WIDTH.toFloat() / full.width).roundToInt()
                Bitmap.createScaledBitmap(full, MAX_WIDTH, height, true)
            } else {
                full
            }
            lastScreenshotScale = full.width.toFloat() / small.width

            val jpeg = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg)
            if (small !== full) small.recycle()
            full.recycle()
            return Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)
        } finally {
            res.hardwareBuffer.close()
        }
    }

    // ---------- Test commands (debug builds only, sent from adb) ----------

    private fun registerDebugCommands() {
        if (debugReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    DEBUG_DUMP -> {
                        val tree = dumpTreeJson()
                        Log.i(TAG, "Package ${getActivePackage()}, ${tree.length()} nodes")
                        // One line per node, because Logcat cuts long lines.
                        for (i in 0 until tree.length()) Log.i(TAG, tree.getJSONObject(i).toString())
                    }
                    DEBUG_TAP -> tap(
                        intent.getFloatExtra("x", -1f),
                        intent.getFloatExtra("y", -1f)
                    ) { Log.i(TAG, "Tap finished: $it") }
                    DEBUG_SHOT -> captureScreenshotBase64 { result ->
                        result.onSuccess {
                            Log.i(TAG, "Screenshot: ${it.length} chars, scale $lastScreenshotScale")
                        }.onFailure { Log.w(TAG, "Screenshot failed", it) }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(DEBUG_DUMP)
            addAction(DEBUG_TAP)
            addAction(DEBUG_SHOT)
        }
        // Requiring DUMP means adb can send these but other apps cannot.
        ContextCompat.registerReceiver(
            this, receiver, filter, Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED
        )
        debugReceiver = receiver
    }

    companion object {
        /** The running service, or null if the user has not turned it on. */
        @Volatile
        var instance: AgentAccessibility? = null
            private set

        private const val TAG = "AgentAccessibility"
        private const val MAX_TEXT = 80
        private const val MAX_DEPTH = 60
        private const val MAX_NODES = 500
        private const val MAX_WIDTH = 720
        private const val JPEG_QUALITY = 75
        private const val TAP_MS = 50L
        private const val DEBUG_DUMP = "com.user.agent.DEBUG_DUMP"
        private const val DEBUG_TAP = "com.user.agent.DEBUG_TAP"
        private const val DEBUG_SHOT = "com.user.agent.DEBUG_SHOT"
    }
}
