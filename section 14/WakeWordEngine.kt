package com.user.agent.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.nio.FloatBuffer
import kotlin.math.sqrt

/** All callbacks arrive on the main thread. */
interface VoiceListener {
    /** Wake word heard. Owner not checked yet, so do not act. */
    fun onWake()
    /** Owner verified. 16 kHz mono audio of what came after the wake word. */
    fun onCommand(audio: ShortArray)
    /** Not the owner, or no one enrolled: show "Voice not recognized" or stay quiet. */
    fun onRejected(score: Float)
    fun onError(message: String)
}

/**
 * openWakeWord, three ONNX models in a row:
 * audio -> mel frames -> embedding (last 76 frames) -> score (last 16 embeddings).
 */
internal class WakePipeline(context: Context) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val mel = load(context, "models/melspectrogram.onnx")
    private val embed = load(context, "models/embedding_model.onnx")
    private val wake = load(context, "models/wakeword.onnx")

    private val tail = FloatArray(TAIL)
    private val mels = FloatArray(MEL_FRAMES * BINS)
    private val features = FloatArray(FEATURES * DIM)
    private var seen = 0

    init {
        reset()
    }

    fun reset() {
        tail.fill(0f)
        mels.fill(1f)
        features.fill(0f)
        seen = 0
    }

    /** [chunk] is 1280 samples (80 ms). Returns 0..1. */
    fun score(chunk: ShortArray): Float {
        // Models want raw 16-bit values as floats, not -1..1.
        val audio = FloatArray(TAIL + chunk.size)
        tail.copyInto(audio)
        for (i in chunk.indices) audio[TAIL + i] = chunk[i].toFloat()
        audio.copyInto(tail, 0, audio.size - TAIL)

        val frames = run(mel, audio, 1, audio.size.toLong())
        for (i in frames.indices) frames[i] = frames[i] / 10f + 2f
        push(mels, frames)
        push(features, run(embed, mels, 1, MEL_FRAMES.toLong(), BINS.toLong(), 1))
        val score = run(wake, features, 1, FEATURES.toLong(), DIM.toLong())[0]
        return if (++seen <= WARMUP) 0f else score
    }

    private fun push(buffer: FloatArray, fresh: FloatArray) {
        buffer.copyInto(buffer, 0, fresh.size)
        fresh.copyInto(buffer, buffer.size - fresh.size)
    }

    private fun run(session: OrtSession, data: FloatArray, vararg shape: Long): FloatArray =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).use { input ->
            session.run(mapOf(session.inputNames.first() to input)).use { result ->
                val out = (result.get(0) as OnnxTensor).floatBuffer
                FloatArray(out.remaining()).also { out.get(it) }
            }
        }

    private fun load(context: Context, asset: String): OrtSession {
        val bytes = context.assets.open(asset).use { it.readBytes() }
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            env.createSession(bytes, options)
        }
    }

    override fun close() {
        mel.close()
        embed.close()
        wake.close()
    }

    private companion object {
        const val TAIL = 480
        const val BINS = 32
        const val MEL_FRAMES = 76
        const val FEATURES = 16
        const val DIM = 96
        const val WARMUP = 5
    }
}

/** Foreground mic service. Start it while the app is on screen. */
class WakeWordEngine : Service() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: RuntimeException) {
            report("Cannot start microphone service: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (worker?.isAlive != true) {
            running = true
            worker = Thread({ listen() }, "wake-word").also { it.start() }
        }
        // Android does not allow a mic service to restart itself from the background.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        worker?.join(1_000) // free the mic before enrollment wants it
        super.onDestroy()
    }

    @SuppressLint("MissingPermission") // checked in start()
    private fun listen() {
        var recorder: AudioRecord? = null
        try {
            val verifier = SpeakerVerifier(this)
            WakePipeline(this).use { pipeline ->
                val min = AudioRecord.getMinBufferSize(
                    SpeakerVerifier.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                )
                val mic = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, SpeakerVerifier.RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min, SpeakerVerifier.RATE * 2),
                )
                recorder = mic
                check(mic.state == AudioRecord.STATE_INITIALIZED) { "Microphone not available" }
                mic.startRecording()
                watch(mic, pipeline, verifier)
            }
        } catch (e: Exception) {
            if (running) {
                report(e.message ?: e.javaClass.simpleName)
                stopSelf()
            }
        } finally {
            recorder?.release()
        }
    }

    private fun watch(mic: AudioRecord, pipeline: WakePipeline, verifier: SpeakerVerifier) {
        val recent = ArrayDeque<ShortArray>() // about 2 s, holds the wake phrase
        while (running) {
            val chunk = readChunk(mic) ?: return
            recent.addLast(chunk)
            if (recent.size > PRE_ROLL) recent.removeFirst()

            if (pipeline.score(chunk) < WAKE_THRESHOLD) continue
            main.post { listener?.onWake() }
            // The quietest moments before the wake word are the room noise.
            val noise = recent.map { rms(it) }.sorted()[recent.size / 10]
            handleCommand(mic, verifier, recent.toList(), noise)
            recent.clear()
            pipeline.reset()
        }
    }

    private fun handleCommand(
        mic: AudioRecord,
        verifier: SpeakerVerifier,
        wakeAudio: List<ShortArray>,
        noise: Double,
    ) {
        val loud = maxOf(noise * 3, SpeakerVerifier.SPEECH_RMS)
        val command = mutableListOf<ShortArray>()
        var spoken = 0
        var quiet = 0
        while (running && command.size < MAX_CHUNKS) {
            val chunk = readChunk(mic) ?: return
            command.add(chunk)
            // First chunks can still be the end of the wake word.
            if (command.size > SKIP_CHUNKS && rms(chunk) > loud) {
                spoken++
                quiet = 0
            } else {
                quiet++
            }
            if (spoken > 0 && quiet >= END_SILENCE) break
            if (spoken == 0 && command.size >= NO_SPEECH) return
        }
        if (!running || spoken == 0) return

        val audio = join(command)
        // Judge the command itself, so a stranger cannot ride on the owner's wake word.
        // Only very short commands borrow the wake phrase for more voice.
        val sample = if (spoken >= LONG_ENOUGH) audio else join(wakeAudio + command)
        val result = verifier.verify(sample, noisy = noise > NOISY_RMS)
        main.post {
            if (!running) return@post
            if (result.verified) listener?.onCommand(audio) else listener?.onRejected(result.score)
        }
    }

    /** Exactly 80 ms, or null when stopping. */
    private fun readChunk(mic: AudioRecord): ShortArray? {
        val chunk = ShortArray(CHUNK)
        var filled = 0
        while (filled < CHUNK) {
            if (!running) return null
            val n = mic.read(chunk, filled, CHUNK - filled)
            check(n > 0) { "Microphone read failed ($n)" }
            filled += n
        }
        return chunk
    }

    private fun rms(chunk: ShortArray) = sqrt(chunk.sumOf { it.toDouble() * it } / chunk.size)

    private fun join(chunks: List<ShortArray>): ShortArray {
        val out = ShortArray(chunks.sumOf { it.size })
        var at = 0
        for (c in chunks) {
            c.copyInto(out, at)
            at += c.size
        }
        return out
    }

    private fun report(message: String) {
        main.post { listener?.onError(message) }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Voice listening", NotificationManager.IMPORTANCE_LOW)
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Listening for wake word")
            .setOngoing(true)
            .build()
    }

    companion object {
        /** Set before start(). Clear it when your screen or service goes away. */
        @Volatile var listener: VoiceListener? = null

        /** False if the microphone permission is missing. */
        fun start(context: Context): Boolean {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) return false
            context.startForegroundService(Intent(context, WakeWordEngine::class.java))
            return true
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeWordEngine::class.java))
        }

        private const val CHANNEL = "voice"
        private const val NOTIFICATION_ID = 14
        private const val WAKE_THRESHOLD = 0.5f
        private const val CHUNK = 1280
        private const val PRE_ROLL = 25
        private const val SKIP_CHUNKS = 3
        private const val END_SILENCE = 15 // 1.2 s
        private const val NO_SPEECH = 38 // 3 s
        private const val MAX_CHUNKS = 100 // 8 s
        private const val LONG_ENOUGH = 19 // 1.5 s of speech
        private const val NOISY_RMS = 600.0
    }
}
