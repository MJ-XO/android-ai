package com.user.agent.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import android.speech.tts.TextToSpeech as AndroidTts

/** Cuts text into sentences, so speech can start before all of it is ready. */
fun splitSentences(text: String, max: Int = 300): List<String> =
    text.split(Regex("(?<=[.!?\u0964])\s+|\n+"))
        .flatMap { sentence ->
            val parts = mutableListOf<String>()
            var rest = sentence.trim()
            while (rest.length > max) {
                val space = rest.lastIndexOf(' ', max)
                val cut = if (space > 0) space else max
                parts += rest.substring(0, cut).trim()
                rest = rest.substring(cut).trim()
            }
            parts + rest
        }
        .filter { it.isNotEmpty() }

/**
 * Offline text to speech with 3-tier priority:
 *  1. Trained Custom AI Voice (zero-shot ZipVoice cloning from CustomVoiceTrainer sample)
 *  2. Neural offline voice (Kokoro-82M or Piper VITS in Android/data/com.user.agent/files/models/tts/)
 *  3. Built-in Android offline TTS fallback (zero wait)
 */
class TextToSpeech private constructor(private val app: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val trainer = CustomVoiceTrainer(app)

    @Volatile private var customEngine: OfflineTts? = null
    @Volatile private var neural: OfflineTts? = null
    @Volatile private var loading = false
    @Volatile private var loadFailed = false
    @Volatile private var generation = 0

    private val androidReady = CompletableDeferred<Boolean>()
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val android: AndroidTts = AndroidTts(app) { status ->
        androidReady.complete(status == AndroidTts.SUCCESS)
    }

    init {
        android.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit
            override fun onDone(utteranceId: String) = end(utteranceId, true)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) = end(utteranceId, false)
            override fun onStop(utteranceId: String, interrupted: Boolean) = end(utteranceId, false)
        })
        preload()
    }

    private fun end(id: String, ok: Boolean) {
        waiting.remove(id)?.complete(ok)
    }

    /** Re-scans models and trained voice samples (call right after training a new voice sample). */
    fun reload() {
        loadFailed = false
        preload()
    }

    /** Loads neural and custom-voice models in the background. Nobody waits for it. */
    fun preload() {
        if ((neural != null && customEngine != null) || loading || loadFailed) return
        loading = true
        scope.launch {
            try {
                if (customEngine == null) customEngine = loadZipVoice()
                if (neural == null) neural = loadStandardNeural()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Natural voice failed to load", e)
                loadFailed = true
            } catch (e: UnsatisfiedLinkError) {
                Log.w(TAG, "Natural voice library is missing", e)
                loadFailed = true
            } finally {
                loading = false
            }
        }
    }

    /**
     * Loads sherpa-onnx ZipVoice zero-shot cloning model if present in
     * Android/data/com.user.agent/files/models/tts/zipvoice/.
     * Uses reflection on OfflineTtsZipvoiceModelConfig so builds stay compatible across sherpa-onnx AAR versions.
     */
    private fun loadZipVoice(): OfflineTts? {
        val dir = File(app.getExternalFilesDir("models/tts"), "zipvoice")
        val files = dir.listFiles() ?: return null
        val encoder = files.firstOrNull { it.name.contains("encoder") && it.name.endsWith(".onnx") } ?: return null
        val decoder = files.firstOrNull { it.name.contains("decoder") && it.name.endsWith(".onnx") } ?: return null
        val vocoder = files.firstOrNull { it.name.contains("vocoder") && it.name.endsWith(".onnx") } ?: return null
        val tokens = files.firstOrNull { it.name == "tokens.txt" } ?: return null
        val dataDir = files.firstOrNull { it.name == "espeak-ng-data" && it.isDirectory } ?: return null
        val lexicon = files.firstOrNull { it.name.startsWith("lexicon") && it.name.endsWith(".txt") }

        return runCatching {
            val zipCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsZipvoiceModelConfig")
            val zipCfg = zipCls.getDeclaredConstructor().newInstance()
            setField(zipCfg, "tokens", tokens.absolutePath)
            setField(zipCfg, "encoder", encoder.absolutePath)
            setField(zipCfg, "decoder", decoder.absolutePath)
            setField(zipCfg, "vocoder", vocoder.absolutePath)
            setField(zipCfg, "dataDir", dataDir.absolutePath)
            if (lexicon != null) setField(zipCfg, "lexicon", lexicon.absolutePath)

            val modelCfg = OfflineTtsModelConfig(numThreads = 4)
            setField(modelCfg, "zipvoice", zipCfg)
            OfflineTts(config = OfflineTtsConfig(model = modelCfg))
        }.onFailure {
            Log.w(TAG, "ZipVoice custom voice engine unavailable in current sherpa-onnx AAR", it)
        }.getOrNull()
    }

    private fun loadStandardNeural(): OfflineTts? {
        val dir = app.getExternalFilesDir("models/tts") ?: return null
        val files = dir.listFiles() ?: return null
        val model = files.firstOrNull { it.name.endsWith(".onnx") } ?: return null
        val tokens = files.firstOrNull { it.name == "tokens.txt" } ?: return null
        // A missing voice data folder would crash inside the library.
        val data = files.firstOrNull { it.name == "espeak-ng-data" && it.isDirectory } ?: return null
        val voices = files.firstOrNull { it.name == "voices.bin" } // only Kokoro has it

        val modelConfig = if (voices != null) {
            val lexicon = files.filter { it.name.startsWith("lexicon") && it.name.endsWith(".txt") }
                .joinToString(",") { it.absolutePath }
            OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = model.absolutePath,
                    voices = voices.absolutePath,
                    tokens = tokens.absolutePath,
                    dataDir = data.absolutePath,
                    lexicon = lexicon
                ),
                numThreads = 4
            )
        } else {
            OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = model.absolutePath,
                    tokens = tokens.absolutePath,
                    dataDir = data.absolutePath
                ),
                numThreads = 2
            )
        }
        return OfflineTts(config = OfflineTtsConfig(model = modelConfig))
    }

    /** Speaks and waits until finished. False if it was stopped or could not speak. */
    suspend fun speak(text: String): Boolean {
        val mine = generation
        return lock.withLock {
            if (mine != generation) return@withLock false
            val hindi = text.any { it in '\u0900'..'\u097F' }
            val parts = splitSentences(text)

            val custom = customEngine
            val sample = if (!hindi && custom != null) trainer.loadSample() else null
            if (custom != null && sample != null) {
                if (speakCloned(custom, sample, parts, mine)) return@withLock true
            }

            val voice = neural
            if (voice != null && !hindi) {
                speakNeural(voice, parts, mine)
            } else {
                preload()
                speakAndroid(parts, if (hindi) Locale("hi", "IN") else Locale("en", "IN"), mine)
            }
        }
    }

    /** Stops the current speech and anything queued. */
    fun stop() {
        generation++
        android.stop()
        waiting.keys.toList().forEach { end(it, false) }
    }

    private suspend fun speakCloned(
        engine: OfflineTts,
        sample: CustomVoiceSample,
        parts: List<String>,
        mine: Int,
    ): Boolean = withContext(Dispatchers.Default) {
        for (part in parts) {
            if (mine != generation) return@withContext false
            val audio = generateWithSample(engine, part, sample) ?: return@withContext false
            if (audio.samples.isEmpty()) return@withContext false
            if (!play(audio.samples, audio.sampleRate, mine)) return@withContext false
        }
        true
    }

    /** Invokes sherpa-onnx OfflineTts.generateWithConfig(text, GenerationConfig(...)) safely. */
    private fun generateWithSample(
        engine: OfflineTts,
        text: String,
        sample: CustomVoiceSample,
    ): GeneratedAudio? = runCatching {
        val genCfgCls = Class.forName("com.k2fsa.sherpa.onnx.GenerationConfig")
        val cfg = genCfgCls.getDeclaredConstructor().newInstance()
        setField(cfg, "speed", 1.0f)
        setField(cfg, "numSteps", 4)
        setField(cfg, "referenceAudio", sample.samples)
        setField(cfg, "referenceSampleRate", sample.sampleRate)
        setField(cfg, "referenceText", sample.referenceText)

        val method = engine.javaClass.methods.firstOrNull {
            it.name == "generateWithConfig" && it.parameterTypes.size >= 2 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == genCfgCls
        } ?: return null

        val result = if (method.parameterTypes.size == 2) {
            method.invoke(engine, text, cfg)
        } else {
            method.invoke(engine, text, cfg, null)
        }
        result as? GeneratedAudio
    }.onFailure {
        Log.w(TAG, "Custom voice synthesis failed; falling back to default voice", it)
    }.getOrNull()

    private fun setField(target: Any, name: String, value: Any) {
        val setterName = "set" + name.replaceFirstChar { it.uppercaseChar() }
        val setter = target.javaClass.methods.firstOrNull {
            it.name == setterName && it.parameterTypes.size == 1
        }
        if (setter != null) {
            setter.invoke(target, value)
            return
        }
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private suspend fun speakAndroid(parts: List<String>, locale: Locale, mine: Int): Boolean {
        if (withTimeoutOrNull(INIT_TIMEOUT_MS) { androidReady.await() } != true) return false
        if (android.setLanguage(locale) < AndroidTts.LANG_AVAILABLE) return false
        val offline = runCatching {
            android.voices?.filter {
                it.locale.language == locale.language && !it.isNetworkConnectionRequired &&
                    AndroidTts.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features
            }?.sortedByDescending { it.locale.country == locale.country }?.firstOrNull()
        }.getOrNull()
        if (offline != null) android.voice = offline

        for (part in parts) {
            if (mine != generation) return false
            val id = UUID.randomUUID().toString()
            val done = CompletableDeferred<Boolean>()
            waiting[id] = done
            try {
                if (android.speak(part, AndroidTts.QUEUE_ADD, null, id) != AndroidTts.SUCCESS) return false
                if (withTimeoutOrNull(PART_TIMEOUT_MS) { done.await() } != true) return false
            } finally {
                waiting.remove(id)
                if (!done.isCompleted) android.stop()
            }
        }
        return true
    }

    private suspend fun speakNeural(voice: OfflineTts, parts: List<String>, mine: Int): Boolean =
        withContext(Dispatchers.Default) {
            for (part in parts) {
                if (mine != generation) return@withContext false
                val audio = voice.generate(part, 0, 1.0f)
                if (audio.samples.isEmpty()) return@withContext false
                if (!play(audio.samples, audio.sampleRate, mine)) return@withContext false
            }
            true
        }

    private suspend fun play(samples: FloatArray, rate: Int, mine: Int): Boolean = withContext(Dispatchers.IO) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
                    .coerceAtLeast(rate)
            )
            .build()
        try {
            track.play()
            val step = rate / 10
            var at = 0
            while (at < samples.size) {
                ensureActive()
                if (mine != generation) return@withContext false
                val written = track.write(samples, at, minOf(step, samples.size - at), AudioTrack.WRITE_BLOCKING)
                if (written <= 0) return@withContext false
                at += written
            }
            track.stop()
            withTimeoutOrNull(samples.size * 1000L / rate + 500) {
                while (track.playbackHeadPosition < samples.size && mine == generation) delay(50)
            }
            mine == generation
        } finally {
            track.release()
        }
    }

    companion object {
        private const val TAG = "TextToSpeech"
        private const val INIT_TIMEOUT_MS = 5_000L
        private const val PART_TIMEOUT_MS = 60_000L

        @SuppressLint("StaticFieldLeak")
        @Volatile private var shared: TextToSpeech? = null

        /** One shared instance, so the voice model is loaded only once. */
        fun get(context: Context): TextToSpeech = shared ?: synchronized(this) {
            shared ?: TextToSpeech(context.applicationContext).also { shared = it }
        }
    }
}
