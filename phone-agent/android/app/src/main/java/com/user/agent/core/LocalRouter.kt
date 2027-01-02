package com.user.agent.core

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.user.agent.data.AppInventorySync
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed class RouteResult {
    /** The command was ours. [reply] says what happened, including failures. */
    data class Handled(val reply: String) : RouteResult()

    /** Not ours: pass to the next tier. */
    object Miss : RouteResult()
}

/**
 * Tier 1: instant commands, no network.
 *
 * [shell] runs one command through the Step 03 Shizuku bridge and returns its
 * "exit=<code>\n<output>" string. Wrap it with SafetyGate.checkShell if wanted.
 */
class LocalRouter(
    context: Context,
    private val inventory: AppInventorySync,
    private val shell: suspend (String) -> String,
) {
    private val appContext = context.applicationContext
    private val audio = appContext.getSystemService(AudioManager::class.java)
    private val camera = appContext.getSystemService(CameraManager::class.java)

    @Volatile private var torchOn = false

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            if (cameraId == flashCameraId()) torchOn = enabled
        }
    }

    init {
        camera.registerTorchCallback(torchCallback, Handler(Looper.getMainLooper()))
    }

    /** Call when the owner of this router is destroyed. */
    fun close() = camera.unregisterTorchCallback(torchCallback)

    suspend fun route(raw: String): RouteResult = withContext(Dispatchers.IO) {
        val command = CommandParser.parse(raw) ?: return@withContext RouteResult.Miss
        try {
            execute(command)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RouteResult.Handled("That failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun execute(command: Command): RouteResult = when (command) {
        is Command.Wifi -> run("svc wifi ${verb(command.on)}", "Wi-Fi ${state(command.on)}")
        is Command.MobileData -> run("svc data ${verb(command.on)}", "Mobile data ${state(command.on)}")
        is Command.Airplane -> run(
            "cmd connectivity airplane-mode ${verb(command.on)}",
            "Airplane mode ${state(command.on)}",
        )
        is Command.Volume -> setVolume(command)
        is Command.Torch -> setTorch(command.on ?: !torchOn)
        is Command.Kill -> kill(command.app)
        is Command.Launch -> launch(command.app)
    }

    private suspend fun run(cmd: String, success: String): RouteResult {
        val result = shell(cmd)
        val ok = result.lineSequence().firstOrNull()?.trim() == "exit=0"
        return RouteResult.Handled(if (ok) success else "Command failed: $result")
    }

    private suspend fun setVolume(command: Command.Volume): RouteResult {
        val stream = AudioManager.STREAM_MUSIC
        val max = audio.getStreamMaxVolume(stream)
        val now = audio.getStreamVolume(stream)
        val level = when (command.kind) {
            VolumeKind.UP -> now + 2
            VolumeKind.DOWN -> now - 2
            VolumeKind.MAX -> max
            VolumeKind.MUTE -> 0
            // "50%" or a number above the step count means percent.
            VolumeKind.SET ->
                if (command.percent || command.value > max) {
                    (command.value.coerceAtMost(100) * max / 100.0).roundToInt()
                } else {
                    command.value
                }
        }.coerceIn(0, max)
        return run("cmd media_session volume --stream $stream --set $level", "Volume $level of $max")
    }

    private fun flashCameraId(): String? = camera.cameraIdList.firstOrNull {
        camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    }

    private fun setTorch(on: Boolean): RouteResult {
        val id = flashCameraId() ?: return RouteResult.Handled("This phone has no flashlight")
        camera.setTorchMode(id, on)
        torchOn = on
        return RouteResult.Handled("Flashlight ${state(on)}")
    }

    private suspend fun kill(app: String): RouteResult {
        val pkg = inventory.findPackage(app) ?: return RouteResult.Miss
        if (pkg == appContext.packageName || pkg in PROTECTED) {
            return RouteResult.Handled("I won't stop $app")
        }
        // Package goes into a shell string, so check its shape first.
        if (!PACKAGE_NAME.matches(pkg)) return RouteResult.Miss
        return run("am force-stop $pkg", "Stopped $app")
    }

    /** Android may block this from the background unless overlay permission is granted. */
    private suspend fun launch(app: String): RouteResult {
        val pkg = inventory.findPackage(app) ?: return RouteResult.Miss
        val intent = appContext.packageManager.getLaunchIntentForPackage(pkg)
            ?: return RouteResult.Miss
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        withContext(Dispatchers.Main) { appContext.startActivity(intent) }
        return RouteResult.Handled("Opening $app")
    }

    private fun verb(on: Boolean) = if (on) "enable" else "disable"
    private fun state(on: Boolean) = if (on) "on" else "off"

    private companion object {
        val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
        val PROTECTED = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "moe.shizuku.privileged.api",
        )
    }
}

internal enum class VolumeKind { SET, UP, DOWN, MAX, MUTE }

internal sealed class Command {
    data class Wifi(val on: Boolean) : Command()
    data class MobileData(val on: Boolean) : Command()
    data class Airplane(val on: Boolean) : Command()
    data class Torch(val on: Boolean?) : Command() // null = toggle
    data class Volume(val kind: VolumeKind, val value: Int = 0, val percent: Boolean = false) : Command()
    data class Kill(val app: String) : Command()
    data class Launch(val app: String) : Command()
}

/** Pure text matching. Whole sentence must match, so complex requests fall through. */
internal object CommandParser {
    private const val WIFI = "wi ?fi"
    private const val DATA = "(?:mobile|cellular) ?data"
    private const val AIR = "(?:airplane|aeroplane|flight)(?: mode)?"
    private const val TORCH = "(?:flash ?light|torch)"

    private val filler = Regex("^(?:(?:hey|ok|okay|please|can you|could you) )+|(?: (?:please|now))+$")
    private val volumeSet = Regex("(?:set |change )?(?:the )?(?:media )?volume (?:to |at )?(\\d{1,3}) ?(%|percent)?")
    private val volumeStep = Regex(
        "(?:turn (?:up|down) (?:the )?volume|(?:turn |increase |decrease |raise |lower )(?:the )?volume(?: (?:up|down))?|(?:the )?volume (?:up|down))"
    )
    private val kill = Regex("(?:kill|close|quit|force ?stop|force close) (?:the )?(.+?)(?: app)?")
    private val launch = Regex("(?:open|launch|start) (?:the )?(.+?)(?: app)?")

    fun parse(raw: String): Command? {
        val text = raw.lowercase(Locale.ROOT)
            .replace("wi-fi", "wifi")
            .replace(Regex("[,!?]|\\.(?=\\s|$)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .replace(filler, "")

        toggle(text, WIFI)?.let { return Command.Wifi(it) }
        toggle(text, DATA)?.let { return Command.MobileData(it) }
        toggle(text, AIR)?.let { return Command.Airplane(it) }
        toggle(text, TORCH)?.let { return Command.Torch(it) }
        if (Regex("(?:toggle )?(?:the )?$TORCH").matches(text)) return Command.Torch(null)

        volumeSet.matchEntire(text)?.let {
            return Command.Volume(VolumeKind.SET, it.groupValues[1].toInt(), it.groupValues[2].isNotEmpty())
        }
        if (volumeStep.matches(text)) {
            val down = listOf("down", "decrease", "lower").any { it in text }
            val up = listOf("up", "increase", "raise").any { it in text }
            if (up != down) return Command.Volume(if (up) VolumeKind.UP else VolumeKind.DOWN)
        }
        if (text == "mute" || text == "mute volume") return Command.Volume(VolumeKind.MUTE)
        if (text == "max volume" || text == "full volume") return Command.Volume(VolumeKind.MAX)

        kill.matchEntire(text)?.let { return Command.Kill(it.groupValues[1]) }
        launch.matchEntire(text)?.let { return Command.Launch(it.groupValues[1]) }
        return null
    }

    /** "turn off X", "turn X off", "X off", "enable X". */
    private fun toggle(text: String, thing: String): Boolean? {
        val t = "(?:the |my )?$thing"
        val patterns = listOf(
            "(?:turn|switch) (on|off) $t",
            "(?:turn |switch )?$t (on|off)",
            "(enable|disable) $t",
        )
        for (p in patterns) {
            val word = Regex(p).matchEntire(text)?.groupValues?.get(1) ?: continue
            return word == "on" || word == "enable"
        }
        return null
    }
}
