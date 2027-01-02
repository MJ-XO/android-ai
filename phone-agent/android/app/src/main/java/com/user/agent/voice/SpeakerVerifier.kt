package com.user.agent.voice

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.sqrt

data class Verification(val verified: Boolean, val score: Float)

/** Is this the owner's voice? Runs on the phone. Audio is never saved. Call off the main thread. */
class SpeakerVerifier(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("voice_owner", Context.MODE_PRIVATE)

    private val extractor by lazy {
        SpeakerEmbeddingExtractor(
            assetManager = appContext.assets,
            config = SpeakerEmbeddingExtractorConfig(model = MODEL, numThreads = 2),
        )
    }

    fun isEnrolled(): Boolean = loadOwner() != null

    fun forgetOwner() = prefs.edit().clear().apply()

    /**
     * Records one enrollment phrase (blocks for 3 s). Needs RECORD_AUDIO.
     * Stop WakeWordEngine first so the microphone is free.
     */
    @SuppressLint("MissingPermission")
    fun recordPhrase(): ShortArray {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE),
        )
        try {
            check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone not available" }
            val audio = ShortArray(RATE * PHRASE_SECONDS)
            recorder.startRecording()
            var filled = 0
            while (filled < audio.size) {
                val n = recorder.read(audio, filled, audio.size - filled)
                check(n > 0) { "Microphone read failed ($n)" }
                filled += n
            }
            return audio
        } finally {
            recorder.release()
        }
    }

    /** Average of 3 phrases, normalised, saved encrypted. */
    fun enroll(phrases: List<ShortArray>) {
        require(phrases.size == PHRASES) { "Need $PHRASES phrases" }
        val vectors = phrases.map { phrase ->
            require(spokenSamples(phrase) >= RATE) { "Too quiet or short. Say the phrase again." }
            embed(phrase)
        }
        val mean = FloatArray(vectors[0].size) { i -> vectors.map { it[i] }.average().toFloat() }
        save(normalize(mean))
    }

    /** Enrolls the owner voiceprint from a single 16-bit PCM WAV sample (3-30 s). */
    fun enrollFromWavUri(uri: Uri) {
        val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Could not read voice sample")
        val (mono, srcRate) = CustomVoiceTrainer.decodeWavPcm16(bytes)
            ?: error("Voice sample must be an uncompressed 16-bit PCM .wav")
        val pcm16k = CustomVoiceTrainer.resampleLinear(mono, srcRate, RATE)
        require(spokenSamples(pcm16k) >= RATE) { "Voice sample is too quiet or too short" }
        save(embed(pcm16k))
    }

    /** Fails closed: nobody enrolled means nobody is verified. */
    fun verify(audio: ShortArray, noisy: Boolean): Verification {
        val owner = loadOwner() ?: return Verification(false, 0f)
        if (audio.size < RATE / 2) return Verification(false, 0f)
        val voice = embed(audio)
        if (voice.size != owner.size) return Verification(false, 0f) // model changed: enroll again
        var score = 0f
        for (i in voice.indices) score += voice[i] * owner[i]
        return Verification(score >= if (noisy) NOISY_THRESHOLD else QUIET_THRESHOLD, score)
    }

    private fun spokenSamples(audio: ShortArray): Int =
        audio.asList().chunked(320).filter { frame ->
            sqrt(frame.sumOf { it.toDouble() * it } / frame.size) > SPEECH_RMS
        }.sumOf { it.size }

    @Synchronized
    private fun embed(audio: ShortArray): FloatArray {
        val stream = extractor.createStream()
        try {
            stream.acceptWaveform(FloatArray(audio.size) { audio[it] / 32768f }, RATE)
            stream.inputFinished()
            check(extractor.isReady(stream)) { "Audio too short" }
            return normalize(extractor.compute(stream))
        } finally {
            stream.release()
        }
    }

    private fun normalize(v: FloatArray): FloatArray {
        val length = sqrt(v.sumOf { it.toDouble() * it }).toFloat()
        return if (length == 0f) v else FloatArray(v.size) { v[it] / length }
    }

    /* The voiceprint is encrypted with a key that never leaves Android Keystore. */

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    private fun save(vector: FloatArray) {
        val plain = ByteBuffer.allocate(vector.size * 4).apply { vector.forEach { putFloat(it) } }.array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(plain)
        prefs.edit().putString("vector", Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
    }

    private fun loadOwner(): FloatArray? {
        val text = prefs.getString("vector", null) ?: return null
        return try {
            val sealed = Base64.decode(text, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12))
            val plain = ByteBuffer.wrap(cipher.doFinal(sealed, 12, sealed.size - 12))
            FloatArray(plain.remaining() / 4) { plain.getFloat() }
        } catch (e: java.security.GeneralSecurityException) {
            null // key lost (e.g. restored backup): enroll again
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val RATE = 16_000
        const val PHRASES = 3
        const val SPEECH_RMS = 500.0
        private const val PHRASE_SECONDS = 3
        private const val MODEL = "models/speaker.onnx"
        private const val ALIAS = "voice_owner_key"

        // From the .md. Tune on your own phone and voice.
        const val QUIET_THRESHOLD = 0.50f
        const val NOISY_THRESHOLD = 0.38f
    }
}
