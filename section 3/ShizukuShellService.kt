package com.user.agent.system

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.annotation.Keep
import com.user.agent.BuildConfig
import com.user.agent.IShellService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.system.exitProcess

private const val TIMEOUT_SECONDS = 30L
private const val MAX_OUTPUT_CHARS = 100_000 // Binder transactions fail near 1 MB

/** Runs inside a Shizuku process as shell (uid 2000), not inside the app process. */
class ShizukuShellService : IShellService.Stub {
    @Keep constructor() : super()
    @Keep constructor(context: Context) : this()

    override fun destroy() {
        exitProcess(0)
    }

    override fun exec(command: String): String = try {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        process.outputStream.close() // commands waiting for input get EOF
        val output = StringBuffer()
        // Read while the command runs, or a full pipe would block it.
        val reader = thread(isDaemon = true) {
            try {
                val buffer = CharArray(4096)
                val input = process.inputStream.reader()
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    val room = MAX_OUTPUT_CHARS - output.length
                    if (room > 0) output.append(buffer, 0, minOf(count, room))
                }
            } catch (_: java.io.IOException) {
                // stream closed because the process was killed
            }
        }
        val finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(1000)
        val code = if (finished) process.exitValue() else 124
        "exit=$code\n$output"
    } catch (e: Exception) {
        "exit=-1\n${e.message}"
    }
}

/** App-side helper: asks permission, binds the service once, runs commands. */
object ShizukuBridge {
    private const val REQUEST_CODE = 4201
    private val permissionLock = Mutex()
    private val bindLock = Mutex()

    @Volatile private var service: IShellService? = null
    @Volatile private var pending: CompletableDeferred<IShellService>? = null

    private val args by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuShellService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shell")
            .tag("agent-shell-service")
            .version(BuildConfig.VERSION_CODE) // restarts the service after an app update
            .debuggable(BuildConfig.DEBUG)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) return
            val connected = IShellService.Stub.asInterface(binder)
            service = connected
            pending?.complete(connected)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    /** True if Shizuku is running and new enough. */
    fun isAvailable(): Boolean = Shizuku.pingBinder() && !Shizuku.isPreV11()

    fun hasPermission(): Boolean =
        isAvailable() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

    /** Shows the Shizuku dialog if needed. False if unavailable or denied. */
    suspend fun requestPermission(): Boolean = permissionLock.withLock {
        if (!isAvailable()) return@withLock false
        if (hasPermission()) return@withLock true
        // "Deny and don't ask again": no dialog would appear.
        if (Shizuku.shouldShowRequestPermissionRationale()) return@withLock false
        suspendCancellableCoroutine { continuation ->
            val listener = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != REQUEST_CODE) return
                    Shizuku.removeRequestPermissionResultListener(this)
                    continuation.resume(grantResult == PackageManager.PERMISSION_GRANTED)
                }
            }
            Shizuku.addRequestPermissionResultListener(listener)
            continuation.invokeOnCancellation {
                Shizuku.removeRequestPermissionResultListener(listener)
            }
            Shizuku.requestPermission(REQUEST_CODE)
        }
    }

    /**
     * Returns "exit=<code>\n<output>".
     * Throws IllegalStateException if Shizuku is off or permission is denied.
     */
    suspend fun exec(command: String): String = withContext(Dispatchers.IO) {
        check(requestPermission()) { "Shizuku is not running or permission was denied" }
        bind().exec(command)
    }

    private suspend fun bind(): IShellService = bindLock.withLock {
        service?.takeIf { it.asBinder().pingBinder() }?.let { return@withLock it }
        val waiting = CompletableDeferred<IShellService>()
        pending = waiting
        Shizuku.bindUserService(args, connection)
        try {
            withTimeout(10_000) { waiting.await() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            throw IllegalStateException("Shizuku service did not start", e)
        } finally {
            pending = null
        }
    }
}
