package com.user.agent.data

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

data class InstalledApp(val label: String, val packageName: String)

/**
 * Launchable apps on this phone. Calls PackageManager, so use off the main thread.
 * Needs the MAIN/LAUNCHER <queries> block in AndroidManifest.xml.
 */
class AppInventorySync(context: Context) {
    private val appContext = context.applicationContext

    @Volatile private var cache: List<InstalledApp> = emptyList()
    @Volatile private var loadedAt = 0L

    @Synchronized
    fun refresh(): List<InstalledApp> {
        val pm = appContext.packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION") // flags-object overload is API 33+, minSdk is 30
        val found = pm.queryIntentActivities(query, 0)
        cache = found
            .map { InstalledApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase(Locale.ROOT) }
        loadedAt = System.currentTimeMillis()
        return cache
    }

    fun apps(): List<InstalledApp> = cache.ifEmpty { refresh() }

    /** Exact name match only: a fuzzy match could kill the wrong app. */
    fun findPackage(name: String): String? {
        val wanted = key(name)
        if (wanted.isEmpty()) return null
        fun search(list: List<InstalledApp>) = list.firstOrNull { key(it.label) == wanted }?.packageName

        search(apps())?.let { return it }
        // Maybe installed after last load. Reload, but not on every miss.
        if (System.currentTimeMillis() - loadedAt < STALE_MS) return null
        return search(refresh())
    }

    /** Body for POST /device/sync. */
    fun buildSyncPayload(): JsonObject {
        val metrics = DisplayMetrics()
        val displays = appContext.getSystemService(DisplayManager::class.java)
        @Suppress("DEPRECATION") // works from a non-UI context
        displays.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        val installed = refresh()

        return buildJsonObject {
            put("apps", buildJsonArray {
                installed.forEach { app ->
                    add(buildJsonObject {
                        put("label", JsonPrimitive(app.label))
                        put("package", JsonPrimitive(app.packageName))
                    })
                }
            })
            put("screen", buildJsonObject {
                put("width", JsonPrimitive(metrics.widthPixels))
                put("height", JsonPrimitive(metrics.heightPixels))
                put("densityDpi", JsonPrimitive(metrics.densityDpi))
            })
        }
    }

    private fun key(text: String) = text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private companion object {
        const val STALE_MS = 60_000L
    }
}
