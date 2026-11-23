/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import com.baba.callvault.utils.AppLogger

/**
 * Reads which app is in front, for [LinkChangeAttribution]. Blocking; call off the main thread. Never connects or switches
 * anything: usage access if the user granted it, else the embedded shell only if it is already connected. Null = unreadable
 * (and after Wireless debugging goes off the shell is often gone, which is why unreadable has its own rule).
 */
data class ForegroundRead(val pkg: String?, val source: String)

/** Tries the sources in order and names the one that answered. */
object ForegroundSources {
    fun firstAnswer(sources: List<Pair<String, () -> String?>>): ForegroundRead {
        for ((name, read) in sources) {
            val pkg = runCatching { read() }.getOrNull()
            if (!pkg.isNullOrBlank()) return ForegroundRead(pkg.trim(), name)
        }
        return ForegroundRead(null, "none")
    }
}

object ForegroundAtOffReader {
    private const val TAG = "CV:ForegroundAtOff"
    private const val LOOKBACK_MS = 15_000L
    private const val TOP_CMD = "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'"

    /** Recorder binder (survives adbd), then usage stats (if granted), then the shell (if already connected). */
    fun topPackage(context: Context): ForegroundRead = ForegroundSources.firstAnswer(listOf(
        "recorder" to { fromRecorder() },
        "usage stats" to { fromUsageStats(context) },
        "shell" to { fromShell(context) },
    ))

    private const val RECORDER_WAIT_MS = 1_500L

    /** Asks the recorder process; a recorder that does not know the key answers null. Bounded so a stuck binder cannot hold the read. */
    private fun fromRecorder(): String? = runCatching {
        val service = com.baba.callvault.server.RecorderConnection.service ?: return null
        java.util.concurrent.CompletableFuture
            .supplyAsync { service.diagnosticDump(com.baba.callvault.server.TopActivityReaderKey.VALUE, null) }
            .get(RECORDER_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }.onFailure { AppLogger.d(TAG, "recorder read failed: ${it.javaClass.simpleName}") }.getOrNull()

    private fun fromUsageStats(context: Context): String? = runCatching {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val allowed = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
        if (!allowed) return null
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - LOOKBACK_MS, now)
        val e = UsageEvents.Event()
        var top: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) top = e.packageName
        }
        top
    }.onFailure { AppLogger.d(TAG, "usage stats read failed: ${it.message}") }.getOrNull()

    private fun fromShell(context: Context): String? = runCatching {
        if (!AdbConnectionManager.getInstance(context).isConnected) return null
        val out = AdbShell.openShell(context, TOP_CMD).use { s -> s.openInputStream().use { String(it.readBytes()) } }
        LinkChangeAttribution.topPackageFromDumpsys(out)
    }.onFailure { AppLogger.d(TAG, "shell read failed: ${it.message}") }.getOrNull()
}
