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
import com.user.agent.system.AgentAccessibility
import com.user.agent.voice.CustomVoiceTrainer
import com.user.agent.voice.SpeakerVerifier
import com.user.agent.voice.SttResult
import com.user.agent.voice.TextToSpeech
import com.user.agent.voice.VoiceTrainResult
import com.user.agent.voice.WakeWordEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/** Setup & Voice Training screen: permissions, wake word, owner enrollment, and custom AI voice training. */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var promptHint: TextView
    private val scope = MainScope()
    private var activeJob: Job? = null

    private val app: AgentApplication get() = application as AgentApplication
    private val speech get() = app.stt
    private val verifier get() = app.speakerVerifier
    private val voiceTrainer get() = app.customVoiceTrainer

    private val binderListener = Shizuku.OnBinderReceivedListener { refresh() }
    private val shizukuResultListener =
        Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        status = TextView(this).apply { textSize = 15f }
        promptHint = TextView(this).apply {
            textSize = 14f
            text = "Voice sample prompt:
"${CustomVoiceTrainer.DEFAULT_PROMPT}""
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(status)
            addView(promptHint)

            // Permissions & System Slots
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
            addView(button("Open notification access settings") {
                open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            })
            addView(button("Set as Default Digital Assistant") {
                open(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            })
            addView(button("Allow Shizuku") { requestShizuku() })

            // Post-install Voice Training (Owner Speaker ID + Custom AI Voice Cloning)
            addView(button("Enroll Owner Voice (record 3 phrases)") { enrollOwnerLive() })
            addView(button("Enroll Owner Voice (import .wav sample)") { pickWav(REQUEST_WAV_OWNER) })
            addView(button("Train Custom AI Voice (record 6s sample)") { trainCustomVoiceLive() })
            addView(button("Train Custom AI Voice (import .wav sample)") { pickWav(REQUEST_WAV_CUSTOM) })
            addView(button("Toggle Custom AI Voice on/off") { toggleCustomVoice() })
            addView(button("Clear Trained Voice Samples") { clearTrainedVoices() })

            // Wake Word & Gateway Sync
            addView(button("Start Wake-Word Listening") {
                if (!WakeWordEngine.start(this@MainActivity)) toast("Allow microphone first")
                else toast("Wake-word listening started")
            })
            addView(button("Stop Wake-Word Listening") {
                WakeWordEngine.stop(this@MainActivity)
                toast("Wake-word listening stopped")
            })
            addView(button("Sync Apps & Skills with Gateway") { syncGateway() })
            addView(button("Test Voice (STT + TTS)") { testVoice() })
            if (BuildConfig.DEBUG) addView(button("Test STOP button") { testStop() })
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

    @Deprecated("Uses classic Activity result API to avoid extra androidx.activity dependency.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_WAV_OWNER -> enrollOwnerFromWav(uri)
            REQUEST_WAV_CUSTOM -> trainCustomVoiceFromWav(uri)
        }
    }

    private fun pickWav(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, requestCode)
        } catch (e: ActivityNotFoundException) {
            toast("No file picker available")
        }
    }

    /** Records 3 short phrases to lock wake-word commands to the owner's voice. */
    private fun enrollOwnerLive() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Allow microphone first")
            return
        }
        activeJob?.cancel()
        WakeWordEngine.stop(this)
        activeJob = scope.launch {
            try {
                val phrases = mutableListOf<ShortArray>()
                for (i in 1..SpeakerVerifier.PHRASES) {
                    toast("Speak phrase $i of ${SpeakerVerifier.PHRASES} now (3s)")
                    delay(400)
                    val clip = withContext(Dispatchers.IO) { verifier.recordPhrase() }
                    phrases.add(clip)
                }
                withContext(Dispatchers.IO) { verifier.enroll(phrases) }
                toast("Owner voice enrolled!")
                refresh()
            } catch (e: Exception) {
                toast("Enrollment failed: ${e.message}")
            }
        }
    }

    private fun enrollOwnerFromWav(uri: Uri) {
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                withContext(Dispatchers.IO) { verifier.enrollFromWavUri(uri) }
                toast("Owner voiceprint trained from WAV!")
                refresh()
            } catch (e: Exception) {
                toast("Owner WAV enrollment failed: ${e.message}")
            }
        }
    }

    /** Records a 6-second reference voice sample and activates zero-shot custom AI TTS. */
    private fun trainCustomVoiceLive() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toast("Allow microphone first")
            return
        }
        activeJob?.cancel()
        WakeWordEngine.stop(this)
        TextToSpeech.get(this).stop()
        activeJob = scope.launch {
            toast("Read the prompt sentence aloud now (6 seconds)...")
            delay(500)
            when (val res = voiceTrainer.trainFromMicrophone()) {
                is VoiceTrainResult.Ready -> {
                    TextToSpeech.get(this@MainActivity).reload()
                    toast("Custom AI voice trained (${"%.1f".format(res.durationSec)}s)!")
                    refresh()
                    TextToSpeech.get(this@MainActivity).speak("Custom voice training complete.")
                }
                is VoiceTrainResult.Failed -> toast(res.reason)
            }
        }
    }

    private fun trainCustomVoiceFromWav(uri: Uri) {
        activeJob?.cancel()
        TextToSpeech.get(this).stop()
        activeJob = scope.launch {
            toast("Processing voice sample...")
            when (val res = voiceTrainer.trainFromWavUri(uri, stt = speech)) {
                is VoiceTrainResult.Ready -> {
                    TextToSpeech.get(this@MainActivity).reload()
                    toast("Custom AI voice trained from WAV (${"%.1f".format(res.durationSec)}s)!")
                    refresh()
                    TextToSpeech.get(this@MainActivity).speak("Your custom voice sample is now active.")
                }
                is VoiceTrainResult.Failed -> toast(res.reason)
            }
        }
    }

    private fun toggleCustomVoice() {
        if (!voiceTrainer.hasTrainedSample()) {
            toast("Record or import a voice sample first")
            return
        }
        voiceTrainer.isCustomVoiceEnabled = !voiceTrainer.isCustomVoiceEnabled
        toast("Custom AI voice: ${if (voiceTrainer.isCustomVoiceEnabled) "ON" else "OFF"}")
        refresh()
    }

    private fun clearTrainedVoices() {
        verifier.forgetOwner()
        voiceTrainer.clearSample()
        TextToSpeech.get(this).reload()
        toast("Cleared owner voiceprint and custom AI voice sample")
        refresh()
    }

    private fun syncGateway() {
        activeJob?.cancel()
        activeJob = scope.launch {
            val ok = withContext(Dispatchers.IO) { app.syncWithGateway() }
            toast(if (ok) "Synced apps and skills with gateway" else "Gateway sync failed (check URL/Tailscale)")
        }
    }

    /** Listens, shows the words and speaks them back using the active offline/custom voice. */
    private fun testVoice() {
        val voice = TextToSpeech.get(this)
        activeJob?.cancel()
        voice.stop()
        activeJob = scope.launch {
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
            "Microphone & notifications" to runtime,
            "Draw over other apps" to Settings.canDrawOverlays(this),
            "Accessibility service" to (AgentAccessibility.instance != null),
            "Shizuku" to shizukuGranted(),
            "Owner voiceprint enrolled" to verifier.isEnrolled(),
            "Custom AI voice trained" to voiceTrainer.hasTrainedSample(),
            "Custom AI voice active" to voiceTrainer.isCustomVoiceEnabled,
            "Tier 3 local LLM ready" to app.localLlm.isAvailable,
        ).joinToString("
") { (name, ok) -> "$name: ${if (ok) "yes" else "no"}" }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val REQUEST_RUNTIME = 1
        const val REQUEST_SHIZUKU = 2
        const val REQUEST_WAV_OWNER = 3
        const val REQUEST_WAV_CUSTOM = 4
    }
}
