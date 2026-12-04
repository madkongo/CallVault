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
import androidx.annotation.VisibleForTesting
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
 * G12-B (design W3-G12 §3.4, N2-092): from API 31 that trace is a tombstone protobuf, which the old code kept as decoded
 * binary (registers and memory included). [TraceFormat] now reads it: the header, the signal, the abort message, the causes
 * and the crashing thread's frames, every free text through the export redactor on store and again on print. A trace
 * saved by 2.5.1 (`native_<ts>.txt`) is rewritten at start to its first line and a note, atomically, and never printed.
 *
 * Bounded: [KEEP] traces of either version, oldest dropped; the read is capped by [TombstoneProto.Limits].
 */
object CrashTraceStore {
    private const val TAG = "CV:CrashTrace"
    private const val DIR = "crash_traces"
    private const val KEEP = 4

    /** Written by this version. */
    private const val PREFIX = "native2_"

    /** Written by 2.5.1 and before: raw decoded bytes. Rewritten by [upgradeOld], never printed. */
    private const val OLD_PREFIX = "native_"
    private const val SUFFIX = ".txt"
    private const val TMP = ".tmp"

    const val OLD_FORMAT_NOTE = "(saved by an older version in a raw format; not shown)"

    /** Renames the temporary file over the kept one. A seam: a test makes it fail, as a kill between write and rename would. */
    @VisibleForTesting
    internal var rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) }

    /** Copies traces of crash exits not yet kept, and rewrites older raw traces. Blocking file work: call off the main thread. */
    fun saveNew(context: Context) {
        runCatching {
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            // A leftover .tmp is a write a kill interrupted: the kept file it was meant to replace is still whole.
            dir.listFiles()?.filter { it.name.endsWith(TMP) }?.forEach { runCatching { it.delete() } }
            upgradeOld(dir)
            val am = context.getSystemService(ActivityManager::class.java)
            am?.getHistoricalProcessExitReasons(context.packageName, 0, EXITS_READ)
                ?.filter { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE }
                ?.forEach { save(dir, it) }
            kept(dir).drop(KEEP).forEach { runCatching { it.delete() } }
        }.onFailure { AppLogger.w(TAG, "Could not save crash traces: ${it.javaClass.simpleName}") }
    }

    private fun save(dir: File, info: ApplicationExitInfo) {
        val file = File(dir, "$PREFIX${info.timestamp}$SUFFIX")
        if (file.exists()) return
        // Read with a bound, cleaned as it is stored; written under a temporary name then renamed, so a kill mid-write
        // leaves no half file that looks kept.
        val body = runCatching { info.traceInputStream.use { TraceFormat.lines(it, AppLogger::redactForReport) } }
            .getOrElse { listOf("(the trace could not be read: ${it.javaClass.simpleName})") }
        // Written even when empty, with the reason, so a missing trace is a fact in the report rather than a question,
        // and the same exit is not re-read at every start.
        writeAtomically(dir, file, (listOf(headerLine(info)) + body).joinToString("\n"))
        AppLogger.w(TAG, "Saved the native-crash trace of ${info.processName} (${body.size} lines) for the debug report")
    }

    private fun headerLine(info: ApplicationExitInfo): String = AppLogger.redactForReport(
        "pid=${info.pid} process=${info.processName} importance=${info.importance} status=${info.status} " +
            "description=\"${TraceFormat.printable(info.description.orEmpty())}\" ${com.baba.callvault.utils.RedactorGeneration.HEADER_KEY}",
    )

    /**
     * Each `native_` file of 2.5.1 becomes its first line (our own text, cleaned) and [OLD_FORMAT_NOTE], written to a
     * temporary file and renamed over it. A failed rename leaves the old file, which [reportLines] still never prints.
     */
    @VisibleForTesting
    internal fun upgradeOld(dir: File) {
        dir.listFiles()?.filter { isOld(it.name) }?.forEach { old ->
            runCatching {
                val (first, second) = old.bufferedReader().use { it.readLine().orEmpty() to it.readLine() }
                if (second == OLD_UPGRADED_MARK) return@forEach
                writeAtomically(dir, old, "${AppLogger.redactForReport(TraceFormat.printable(first))}\n$OLD_UPGRADED_MARK\n$OLD_FORMAT_NOTE")
            }.onFailure { AppLogger.w(TAG, "Could not rewrite an older crash trace: ${it.javaClass.simpleName}") }
        }
    }

    private fun writeAtomically(dir: File, target: File, text: String) {
        val tmp = File(dir, target.name + TMP)
        tmp.writeText(text)
        if (!rename(tmp, target)) {
            runCatching { tmp.delete() }
            AppLogger.w(TAG, "Could not move a crash trace into place; the earlier file is kept as it was")
        }
    }

    /** The kept traces for the debug report, newest first. A 2.5.1 file prints its first line only, cleaned again. */
    fun reportLines(context: Context): List<String> = runCatching {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val files = kept(File(context.filesDir, DIR))
        if (files.isEmpty()) return listOf("no native-crash trace kept")
        files.flatMap { f ->
            val at = stampOf(f.name)?.let { time.format(Date(it)) } ?: "?"
            val body = if (isOld(f.name)) {
                listOf(f.bufferedReader().use { it.readLine() }.orEmpty().let { AppLogger.redact(TraceFormat.printable(it), strict = true) }, OLD_FORMAT_NOTE)
            } else {
                // A file without the generation key was written by an older redactor: strict (its first line says which, the rest follow it).
                val lines = f.readLines()
                val strict = !com.baba.callvault.utils.RedactorGeneration.headerStamped(lines.firstOrNull())
                lines.map { AppLogger.redact(TraceFormat.printable(it), strict) }
            }
            listOf("native crash trace, exit $at:") + body.map { "  $it" }
        }
    }.getOrElse { listOf("crash traces unavailable: ${it.javaClass.simpleName}") }

    /** Both versions' files, newest exit first. */
    private fun kept(dir: File): List<File> = dir.listFiles()
        ?.filter { (it.name.startsWith(PREFIX) || isOld(it.name)) && it.name.endsWith(SUFFIX) }
        ?.sortedByDescending { stampOf(it.name) ?: 0L }
        .orEmpty()

    private fun isOld(name: String) = name.startsWith(OLD_PREFIX) && !name.startsWith(PREFIX) && name.endsWith(SUFFIX)

    private fun stampOf(name: String): Long? =
        name.removeSuffix(SUFFIX).removePrefix(PREFIX).removePrefix(OLD_PREFIX).toLongOrNull()

    /** The second line of an upgraded 2.5.1 file: an upgraded file is not rewritten again. */
    private const val OLD_UPGRADED_MARK = "# rewritten by 2.5.2"

    private const val EXITS_READ = 16
}
