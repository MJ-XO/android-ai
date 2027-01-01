package com.user.agent

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.user.agent.core.SafetyGate
import com.user.agent.voice.SpeechToText
import com.user.agent.voice.SttResult
import com.user.agent.voice.TextToSpeech
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import rikka.shizuku.Shizuku

/** Setup screen: shows what is allowed and helps the user allow the rest. */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private val scope = MainScope()
    private val speech by lazy { SpeechToText(this) }
    private var voiceJob: Job? = null

    private val binderListener = Shizuku.OnBinderReceivedListener { refresh() }
    private val shizukuResultListener =
        Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        status = TextView(this).apply { textSize = 16f }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(status)
            addView(button("Allow microphone and notifications") { requestRuntimePermissions() })
            addView(button("Allow drawing over other apps") {
                open(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            })
            addView(button("Open accessibility settings") {
                open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            })
            addView(button("Allow Shizuku") { requestShizuku() })
            if (BuildConfig.DEBUG) addView(button("Test STOP button") { testStop() })
            if (BuildConfig.DEBUG) addView(button("Test voice") { testVoice() })
        }

        // Android 15 draws behind the system bars, so pad around them.
        val scroll = ScrollView(this).apply {
            addView(column)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(scroll)

        Shizuku.addRequestPermissionResultListener(shizukuResultListener)
        Shizuku.addBinderReceivedListenerSticky(binderListener)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        scope.cancel()
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeRequestPermissionResultListener(shizukuResultListener)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
    }

    /** Debug only: listens, shows the words and says them back. */
    private fun testVoice() {
        val voice = TextToSpeech.get(this)
        voiceJob?.cancel()
        voice.stop()
        voiceJob = scope.launch {
            toast("Speak now")
            val reply = when (val heard = speech.listen()) {
                is SttResult.Text -> "You said: ${heard.text}"
                is SttResult.Failed -> heard.reason
            }
            toast(reply)
            voice.speak(reply)
        }
    }

    /** Debug only: a dummy loop that runs until STOP is tapped. */
    private fun testStop() {
        val job = SafetyGate.startLoop(this, MainScope()) {
            while (true) delay(1000)
        }
        if (job == null) toast("Allow drawing over other apps first")
        job?.invokeOnCompletion { Log.i("SafetyGate", "Test loop stopped") }
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast("This screen is not available on this phone")
        }
    }

    private fun runtimePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.RECORD_AUDIO)
        }

    private fun requestRuntimePermissions() {
        requestPermissions(runtimePermissions(), REQUEST_RUNTIME)
    }

    private fun shizukuGranted(): Boolean =
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

    private fun requestShizuku() {
        when {
            !Shizuku.pingBinder() -> toast("Start Shizuku first")
            Shizuku.isPreV11() -> toast("Update Shizuku")
            shizukuGranted() -> toast("Already allowed")
            Shizuku.shouldShowRequestPermissionRationale() ->
                toast("Allow this app inside the Shizuku app")
            else -> Shizuku.requestPermission(REQUEST_SHIZUKU)
        }
    }

    private fun refresh() {
        val runtime = runtimePermissions().all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
        status.text = listOf(
            "Microphone and notifications" to runtime,
            "Draw over other apps" to Settings.canDrawOverlays(this),
            "Shizuku" to shizukuGranted()
        ).joinToString("\n") { (name, ok) -> "$name: ${if (ok) "yes" else "no"}" }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val REQUEST_RUNTIME = 1
        const val REQUEST_SHIZUKU = 2
    }
}
