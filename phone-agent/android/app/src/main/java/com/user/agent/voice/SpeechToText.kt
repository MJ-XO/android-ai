package com.user.agent.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.annotation.RequiresApi
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed class SttResult {
    data class Text(val text: String) : SttResult()
    data class Failed(val reason: String) : SttResult()
}

/** Decides when the speaker has finished. Feed it one loudness value per 100 ms. */
class SilenceDetector(
    private val startLimit: Int = 50, // 5 s with no speech
    private val endSilence: Int = 12, // 1.2 s quiet after speech
    private val maxChunks: Int = 150 // 15 s in total
) {
    private var count = 0
    private var quiet = 0
    private var floor = Float.MAX_VALUE
    var heardSpeech = false
        private set

    /** Returns true when recording should stop. */
    fun add(loudness: Float): Boolean {
        count++
        // The quietest moment so far is taken as the room noise.
        floor = minOf(floor, loudness)
        if (loudness > max(floor * 3, MIN_SPEECH)) {
            heardSpeech = true
            quiet = 0
        } else {
            quiet++
        }
        return count >= maxChunks ||
            (heardSpeech && quiet >= endSilence) ||
            (!heardSpeech && count >= startLimit)
    }

    private companion object {
        const val MIN_SPEECH = 0.015f
    }
}

/**
 * Offline speech to text. Android's on-device recognizer first, Whisper as the fallback.
 * Whisper files (encoder, decoder, tokens) go in Android/data/com.user.agent/files/models/stt/
 */
class SpeechToText(context: Context) {

    private val app = context.applicationContext
    private val whisperLock = Mutex()
    private var whisper: OfflineRecognizer? = null
    private var whisperLanguage = ""

    /** Listens on the microphone. Use "en-IN" for English, "hi-IN" for Hindi. */
    suspend fun listen(language: String = "en-IN"): SttResult {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return SttResult.Failed("Microphone is not allowed")
        }
        // Hindi and Hinglish go to Whisper when it is installed.
        if (language.startsWith("hi") && whisperFiles() != null) return listenWhisper(language)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(app)
        ) {
            // null means Android cannot do this offline, so try Whisper.
            listenAndroid(language)?.let { return it }
        }
        return listenWhisper(language)
    }

    /**
     * For audio already captured, such as the command after the wake word (Step 14).
     * Use this after speaker verification, so the words come from the verified voice.
     * [samples] are mono, -1..1, at most 30 s.
     */
    suspend fun transcribe(samples: FloatArray, sampleRate: Int = RATE, language: String = "en-IN"): SttResult =
        withContext(Dispatchers.Default) {
            whisperLock.withLock {
                try {
                    val recognizer = loadWhisper(language.substringBefore('-'))
                        ?: return@withLock SttResult.Failed("Whisper model is not installed")
                    val stream = recognizer.createStream()
                    try {
                        stream.acceptWaveform(samples, sampleRate)
                        recognizer.decode(stream)
                        val text = recognizer.getResult(stream).text.trim()
                        if (text.isEmpty()) SttResult.Failed("Did not hear anything")
                        else SttResult.Text(text)
                    } finally {
                        stream.release()
                    }
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Whisper failed", e)
                    SttResult.Failed("Whisper failed")
                } catch (e: UnsatisfiedLinkError) {
                    Log.w(TAG, "Whisper library missing", e)
                    SttResult.Failed("Whisper library is missing")
                }
            }
        }

    /** Frees the Whisper model's memory. */
    suspend fun release() = whisperLock.withLock {
        whisper?.release()
        whisper = null
    }

    // ---------- Android on-device recognizer ----------

    @RequiresApi(Build.VERSION_CODES.S)
    private suspend fun listenAndroid(language: String): SttResult? = withContext(Dispatchers.Main) {
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
        try {
            withTimeoutOrNull(LISTEN_TIMEOUT_MS) {
                suspendCancellableCoroutine<SttResult?> { waiting ->
                    var done = false
                    fun finish(result: SttResult?) {
                        if (done) return
                        done = true
                        waiting.resume(result)
                    }
                    recognizer.setRecognitionListener(object : RecognitionListener {
                        override fun onResults(results: Bundle?) {
                            val text = results
                                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                                ?.firstOrNull().orEmpty().trim()
                            finish(
                                if (text.isEmpty()) SttResult.Failed("Did not hear anything")
                                else SttResult.Text(text)
                            )
                        }

                        override fun onError(error: Int) {
                            Log.w(TAG, "Recognizer error $error")
                            finish(
                                when (error) {
                                    SpeechRecognizer.ERROR_NO_MATCH,
                                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                                        SttResult.Failed("Did not hear anything")
                                    // Missing language pack and the like.
                                    else -> null
                                }
                            )
                        }

                        override fun onReadyForSpeech(params: Bundle?) = Unit
                        override fun onBeginningOfSpeech() = Unit
                        override fun onRmsChanged(rmsdB: Float) = Unit
                        override fun onBufferReceived(buffer: ByteArray?) = Unit
                        override fun onEndOfSpeech() = Unit
                        override fun onPartialResults(partialResults: Bundle?) = Unit
                        override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    })
                    recognizer.startListening(
                        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                            .putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                            )
                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    )
                }
            }
        } finally {
            recognizer.destroy()
        }
    }

    // ---------- Whisper ----------

    private suspend fun listenWhisper(language: String): SttResult {
        if (whisperFiles() == null) return SttResult.Failed("No offline speech pack and no Whisper model")
        val samples = record() ?: return SttResult.Failed("Did not hear anything")
        return transcribe(samples, RATE, language)
    }

    /** Records until the speaker stops. Null if nobody spoke or the mic failed. */
    @SuppressLint("MissingPermission") // listen() checks it
    private suspend fun record(): FloatArray? = withContext(Dispatchers.IO) {
        val minBytes = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBytes <= 0) return@withContext null
        val mic = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, max(minBytes, CHUNK * 4)
        )
        try {
            if (mic.state != AudioRecord.STATE_INITIALIZED) return@withContext null
            mic.startRecording()
            val chunk = ShortArray(CHUNK)
            val chunks = mutableListOf<FloatArray>()
            val detector = SilenceDetector()
            var stop = false
            while (!stop) {
                ensureActive()
                val read = mic.read(chunk, 0, CHUNK)
                if (read <= 0) break
                val part = FloatArray(read) { chunk[it] / 32768f }
                chunks += part
                var sum = 0f
                for (s in part) sum += s * s
                stop = detector.add(sqrt(sum / read))
            }
            if (!detector.heardSpeech) return@withContext null
            val all = FloatArray(chunks.sumOf { it.size })
            var at = 0
            for (part in chunks) {
                part.copyInto(all, at)
                at += part.size
            }
            all
        } finally {
            mic.release()
        }
    }

    /** encoder, decoder, tokens. Small int8 files are preferred. */
    private fun whisperFiles(): Triple<File, File, File>? {
        val files = app.getExternalFilesDir("models/stt")?.listFiles() ?: return null
        fun find(part: String, end: String) = files
            .filter { it.name.contains(part) && it.name.endsWith(end) }
            .minByOrNull { it.length() }
        return Triple(
            find("encoder", ".onnx") ?: return null,
            find("decoder", ".onnx") ?: return null,
            find("tokens", ".txt") ?: return null
        )
    }

    // Call only while holding whisperLock.
    private fun loadWhisper(language: String): OfflineRecognizer? {
        whisper?.let { if (language == whisperLanguage) return it }
        val (encoder, decoder, tokens) = whisperFiles() ?: return null
        whisper?.release()
        whisper = null
        val config = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    language = language,
                    task = "transcribe"
                ),
                tokens = tokens.absolutePath,
                numThreads = 2
            )
        )
        whisperLanguage = language
        return OfflineRecognizer(config = config).also { whisper = it }
    }

    private companion object {
        const val TAG = "SpeechToText"
        const val RATE = 16000
        const val CHUNK = 1600 // 100 ms
        const val LISTEN_TIMEOUT_MS = 20_000L
    }
}
