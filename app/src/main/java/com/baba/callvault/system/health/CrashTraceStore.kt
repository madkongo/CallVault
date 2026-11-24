/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the tombstone of a native crash of CallVault so the debug report can show it (BabApps item 104).
 *
 * Two calls were cut off by CRASH_NATIVE on a OnePlus A16 and the report held no crash data: ColorOS
 * filters logcat, and the system keeps an exit's trace only for a while. Android hands the trace over
 * through [ApplicationExitInfo.getTraceInputStream]; this copies it at start-up into private storage,
 * always on (it does not depend on the debug log switch), and the report prints what was kept.
 *
 * Bounded: [MAX_BYTES] per trace, [KEEP] traces, oldest dropped.
 */
object CrashTraceStore {
    private const val TAG = "CV:CrashTrace"
    private const val DIR = "crash_traces"
    private const val MAX_BYTES = 48 * 1024
    private const val KEEP = 4
    private const val READ_LIMIT_CHARS = 256 * 1024

    /** Copies traces of crash exits not yet kept. Blocking file work: call off the main thread. */
    fun saveNew(context: Context) {
        runCatching {
            val am = context.getSystemService(ActivityManager::class.java) ?: return
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                .filter { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE }
                .forEach { info ->
                    val file = File(dir, "native_${info.timestamp}.txt")
                    if (file.exists()) return@forEach
                    // Header and backtrace only (no registers, memory, open files or log lines: those can hold names and
                    // numbers), read with a bound, and written under a temporary name then renamed so a kill mid-write
                    // leaves no half file that looks kept.
                    val text = runCatching { info.traceInputStream?.use { CrashTraceFilter.readBounded(it, READ_LIMIT_CHARS) } }
                        .getOrNull()?.let { CrashTraceFilter.headerAndBacktrace(it) }?.take(MAX_BYTES)
                    // Written even when empty, with the reason, so a missing trace is a fact in the report
                    // rather than a question, and the same exit is not re-read at every start.
                    val body = text?.takeIf { it.isNotBlank() }
                        ?: "(Android kept no trace for this exit; description=\"${info.description}\")"
                    val tmp = File(dir, file.name + ".tmp")
                    tmp.writeText(
                        "pid=${info.pid} process=${info.processName} importance=${info.importance} " +
                            "status=${info.status} description=\"${info.description}\"\n$body"
                    )
                    if (!tmp.renameTo(file)) { runCatching { tmp.delete() }; return@forEach }
                    AppLogger.w(TAG, "Saved the native-crash trace of ${info.processName} (${body.length} chars) for the debug report")
                }
            dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { runCatching { it.delete() } }
            dir.listFiles()?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { runCatching { it.delete() } }
        }.onFailure { AppLogger.w(TAG, "Could not save crash traces: ${it.message}") }
    }

    /** The kept traces for the debug report, newest first. */
    fun reportLines(context: Context): List<String> = runCatching {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val files = File(context.filesDir, DIR).listFiles()?.sortedByDescending { it.name }.orEmpty()
        if (files.isEmpty()) return listOf("no native-crash trace kept")
        files.flatMap { f ->
            val at = f.name.removePrefix("native_").removeSuffix(".txt").toLongOrNull()
            listOf("native crash trace, exit ${at?.let { time.format(Date(it)) } ?: f.name}:") + f.readLines().map { "  $it" }
        }
    }.getOrElse { listOf("crash traces unavailable: ${it.javaClass.simpleName}") }
}
