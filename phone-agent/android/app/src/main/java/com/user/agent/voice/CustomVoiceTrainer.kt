package com.user.agent.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CustomVoiceSample(
    val wavFile: File,
    val samples: FloatArray,
    val sampleRate: Int,
    val referenceText: String,
)

sealed class VoiceTrainResult {
    data class Ready(val durationSec: Float, val transcript: String) : VoiceTrainResult()
    data class Failed(val reason: String) : VoiceTrainResult()
}

/**
 * Post-install custom AI voice trainer.
 * Trains the AI's speaking voice from a single 3-15 s microphone recording or imported .wav file.
 * Saves a normalized 24 kHz mono PCM-16 WAV + reference transcript for sherpa-onnx ZipVoice cloning.
 */
class CustomVoiceTrainer(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val voiceDir: File
        get() = File(app.getExternalFilesDir("models/tts"), "custom_voice").apply { mkdirs() }

    private val refWav: File get() = File(voiceDir, "reference.wav")
    private val refTextFile: File get() = File(voiceDir, "reference_text.txt")

    var isCustomVoiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true) && hasTrainedSample()
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    fun hasTrainedSample(): Boolean =
        refWav.exists() && refWav.length() > 44 && refTextFile.exists() &&
            runCatching { refTextFile.readText().isNotBlank() }.getOrDefault(false)

    fun clearSample() {
        refWav.delete()
        refTextFile.delete()
        prefs.edit().putBoolean(KEY_ENABLED, false).apply()
    }

    /** Records a live sample at 24 kHz mono while the user reads [promptText]. Stop WakeWordEngine first. */
    @SuppressLint("MissingPermission")
    suspend fun trainFromMicrophone(
        promptText: String = DEFAULT_PROMPT,
        durationSeconds: Int = 6,
    ): VoiceTrainResult = withContext(Dispatchers.IO) {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return@withContext VoiceTrainResult.Failed("Microphone permission is required")
        }
        val seconds = durationSeconds.coerceIn(MIN_SECONDS, MAX_SECONDS)
        val minBuf = AudioRecord.getMinBufferSize(
            TARGET_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return@withContext VoiceTrainResult.Failed("24 kHz recording not supported")

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            TARGET_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBuf, TARGET_RATE * 2)
        )
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                return@withContext VoiceTrainResult.Failed("Microphone unavailable")
            }
            val total = TARGET_RATE * seconds
            val pcm = ShortArray(total)
            recorder.startRecording()
            var offset = 0
            while (offset < total) {
                val read = recorder.read(pcm, offset, total - offset)
                if (read <= 0) return@withContext VoiceTrainResult.Failed("Audio capture interrupted")
                offset += read
            }
            saveAndValidate(pcm, TARGET_RATE, promptText)
        } finally {
            recorder.release()
        }
    }

    /**
     * Imports a user-selected PCM-16 WAV file via SAF [uri], resamples to 24 kHz mono,
     * and auto-transcribes via offline Whisper [stt] if [transcript] is blank.
     */
    suspend fun trainFromWavUri(
        uri: Uri,
        transcript: String? = null,
        stt: SpeechToText? = null,
    ): VoiceTrainResult = withContext(Dispatchers.IO) {
        val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return@withContext VoiceTrainResult.Failed("Could not read selected file")
        val decoded = decodeWavPcm16(bytes)
            ?: return@withContext VoiceTrainResult.Failed("File must be an uncompressed 16-bit PCM .wav")

        val (monoSamples, srcRate) = decoded
        val resampled = if (srcRate == TARGET_RATE) monoSamples else resampleLinear(monoSamples, srcRate, TARGET_RATE)
        val duration = resampled.size.toFloat() / TARGET_RATE
        if (duration < MIN_SECONDS || duration > MAX_SECONDS) {
            return@withContext VoiceTrainResult.Failed("Voice sample must be $MIN_SECONDS-$MAX_SECONDS seconds long")
        }

        val resolvedText = transcript?.trim()?.takeIf { it.isNotEmpty() } ?: run {
            if (stt == null) return@withContext VoiceTrainResult.Failed("Provide the transcript for the WAV sample")
            val pcm16k = resampleLinear(monoSamples, srcRate, SpeakerVerifier.RATE)
            val floats16k = FloatArray(pcm16k.size) { pcm16k[it] / 32768f }
            when (val r = stt.transcribe(floats16k, SpeakerVerifier.RATE)) {
                is SttResult.Text -> r.text
                is SttResult.Failed -> DEFAULT_PROMPT
            }
        }
        saveAndValidate(resampled, TARGET_RATE, resolvedText)
    }

    /** Loads the active trained voice sample for ZipVoice zero-shot synthesis. */
    fun loadSample(): CustomVoiceSample? {
        if (!isCustomVoiceEnabled) return null
        val bytes = runCatching { refWav.readBytes() }.getOrNull() ?: return null
        val (pcm, rate) = decodeWavPcm16(bytes) ?: return null
        val text = runCatching { refTextFile.readText().trim() }.getOrNull().orEmpty()
        if (text.isEmpty()) return null
        val floats = FloatArray(pcm.size) { pcm[it] / 32768f }
        return CustomVoiceSample(refWav, floats, rate, text)
    }

    private fun saveAndValidate(pcm: ShortArray, rate: Int, transcript: String): VoiceTrainResult {
        val trimmed = trimSilence(pcm, rate)
        val duration = trimmed.size.toFloat() / rate
        if (duration < MIN_SECONDS) {
            return VoiceTrainResult.Failed("Recording was too quiet or short. Speak clearly for ~6 seconds.")
        }
        val normalized = normalizePeak(trimmed, targetPeak = 0.85f)
        refWav.writeBytes(encodeWavPcm16(normalized, rate))
        refTextFile.writeText(transcript.trim())
        prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        return VoiceTrainResult.Ready(duration, transcript.trim())
    }

    companion object {
        const val TARGET_RATE = 24_000
        const val MIN_SECONDS = 3
        const val MAX_SECONDS = 15
        const val DEFAULT_PROMPT =
            "Hello, I am your personal phone assistant. My voice is ready to help you every day."
        private const val SILENCE_RMS = 350.0
        private const val PREFS = "custom_voice"
        private const val KEY_ENABLED = "enabled"

        internal fun trimSilence(pcm: ShortArray, rate: Int): ShortArray {
            if (pcm.isEmpty()) return pcm
            val frame = max(1, rate / 50) // 20 ms
            var start = 0
            var end = pcm.size
            while (start + frame < end && frameRms(pcm, start, frame) < SILENCE_RMS) start += frame
            while (end - frame > start && frameRms(pcm, end - frame, frame) < SILENCE_RMS) end -= frame
            val pad = rate / 10 // 100 ms natural edge padding
            return pcm.copyOfRange((start - pad).coerceAtLeast(0), (end + pad).coerceAtMost(pcm.size))
        }

        private fun frameRms(pcm: ShortArray, offset: Int, len: Int): Double {
            var sum = 0.0
            val limit = (offset + len).coerceAtMost(pcm.size)
            for (i in offset until limit) {
                val v = pcm[i].toDouble()
                sum += v * v
            }
            return sqrt(sum / max(1, limit - offset))
        }

        internal fun normalizePeak(pcm: ShortArray, targetPeak: Float): ShortArray {
            val peak = pcm.maxOfOrNull { abs(it.toInt()) } ?: 0
            if (peak == 0) return pcm
            val gain = (targetPeak * 32767f) / peak.toFloat()
            return ShortArray(pcm.size) {
                (pcm[it] * gain).roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }

        internal fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
            if (input.isEmpty() || srcRate <= 0 || dstRate <= 0 || srcRate == dstRate) return input.copyOf()
            val outLen = (input.size.toLong() * dstRate / srcRate).toInt().coerceAtLeast(1)
            val ratio = srcRate.toDouble() / dstRate.toDouble()
            return ShortArray(outLen) { i ->
                val pos = i * ratio
                val idx = pos.toInt().coerceIn(0, input.lastIndex)
                val next = (idx + 1).coerceAtMost(input.lastIndex)
                val frac = pos - idx
                ((input[idx] * (1.0 - frac)) + (input[next] * frac)).roundToInt().toShort()
            }
        }

        internal fun decodeWavPcm16(bytes: ByteArray): Pair<ShortArray, Int>? {
            if (bytes.size < 44) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") return null
            var offset = 12
            var channels = 1
            var sampleRate = 0
            var bitsPerSample = 0
            var audioFormat = 0
            var dataOffset = -1
            var dataSize = 0
            while (offset + 8 <= bytes.size) {
                val id = String(bytes, offset, 4)
                val size = buf.getInt(offset + 4)
                val body = offset + 8
                if (size < 0 || body + size > bytes.size) break
                when (id) {
                    "fmt " -> {
                        if (size < 16) return null
                        audioFormat = buf.getShort(body).toInt()
                        channels = buf.getShort(body + 2).toInt()
                        sampleRate = buf.getInt(body + 4)
                        bitsPerSample = buf.getShort(body + 14).toInt()
                    }
                    "data" -> {
                        dataOffset = body
                        dataSize = size
                        break
                    }
                }
                offset = body + size + (size and 1)
            }
            if (audioFormat != 1 || bitsPerSample != 16 || channels !in 1..2 || sampleRate <= 0 || dataOffset < 0) {
                return null
            }
            val frameCount = dataSize / (2 * channels)
            val out = ShortArray(frameCount)
            var pos = dataOffset
            for (i in 0 until frameCount) {
                val left = buf.getShort(pos).toInt()
                pos += 2
                out[i] = if (channels == 2) {
                    val right = buf.getShort(pos).toInt()
                    pos += 2
                    ((left + right) / 2).toShort()
                } else {
                    left.toShort()
                }
            }
            return out to sampleRate
        }

        internal fun encodeWavPcm16(pcm: ShortArray, sampleRate: Int): ByteArray {
            val dataBytes = pcm.size * 2
            val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray())
            buf.putInt(36 + dataBytes)
            buf.put("WAVE".toByteArray())
            buf.put("fmt ".toByteArray())
            buf.putInt(16)
            buf.putShort(1) // PCM
            buf.putShort(1) // Mono
            buf.putInt(sampleRate)
            buf.putInt(sampleRate * 2)
            buf.putShort(2)
            buf.putShort(16)
            buf.put("data".toByteArray())
            buf.putInt(dataBytes)
            for (s in pcm) buf.putShort(s)
            return buf.array()
        }
    }
}
