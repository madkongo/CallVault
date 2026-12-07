/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import com.baba.callvault.system.health.OemKillText
import com.baba.callvault.system.health.OemKillText.CauseKind
import com.baba.callvault.system.health.OemKillText.ExitCause
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * The recorder reading why the app's process died (BabApps #533, design 2.1). The recorder runs as the shell or root uid, which holds
 * DUMP, so the activity manager's own exit history is readable: first through the binder (a structured list), then through
 * `dumpsys activity exit-info` (bounded, parsed per record). Every failure is "could not read", never "no cause": the caller leaves a
 * stopped app alone on it. Reads happen once per idle death and only when the app is in the stopped state (see IdleDeathReturn).
 */
internal object ExitInfoRead {

    enum class Source { BINDER, DUMPSYS, NONE }

    /** How the death's record was found: by the app's known process id, by the time window, or not at all. */
    enum class Match { PID, TIME, NONE }

    /** What one read says. [readable] false = neither route answered; [cause] null with [readable] true = no record fits the death. */
    data class Result(
        val cause: ExitCause?,
        val readable: Boolean,
        val newerUser: Boolean,
        val source: Source,
        val match: Match,
        val reason: Int?,
        val importance: Int?,
    ) {
        companion object {
            val UNREADABLE = Result(null, false, false, Source.NONE, Match.NONE, null, null)
        }
    }

    data class Pick(val death: ExitRecord?, val match: Match, val newerUser: Boolean)

    /** The window around the death in which an exit record is taken as its record when the process id is not known. */
    private const val BEFORE_MS = 60_000L
    private const val AFTER_MS = 5_000L

    /** A record found by process id must still be this recent to the death (a reused id is a different process). */
    private const val PID_MATCH_REACH_MS = 5L * 60 * 1000

    private const val BINDER_MAX_NUM = 16
    private const val DUMPSYS_TIMEOUT_MS = 3_000L
    private const val DUMPSYS = "/system/bin/dumpsys"
    private const val TAG = "CV:RecorderServer"

    fun pick(records: List<ExitRecord>, packageName: String, knownPids: Set<Int>, diedAtWallMs: Long): Pick {
        val mine = records.filter { it.processName == packageName }
        val byPid = mine.filter { it.pid in knownPids && kotlin.math.abs(it.atMillis - diedAtWallMs) <= PID_MATCH_REACH_MS }
            .maxByOrNull { it.atMillis }
        val byTime = mine.filter { it.atMillis in (diedAtWallMs - BEFORE_MS)..(diedAtWallMs + AFTER_MS) }.maxByOrNull { it.atMillis }
        val death = byPid ?: byTime
        val match = when {
            byPid != null -> Match.PID
            byTime != null -> Match.TIME
            else -> Match.NONE
        }
        val newerUser = death != null && mine.any { it.atMillis > death.atMillis && isUserLike(it) }
        return Pick(death, match, newerUser)
    }

    private fun classify(record: ExitRecord): ExitCause = OemKillText.classify(record.reason, record.description, record.importance)

    /** A stop by the user, or one we cannot place: both count as the user's (the answer that leaves the app alone). */
    private fun isUserLike(record: ExitRecord): Boolean = classify(record).kind.let { it == CauseKind.USER || it == CauseKind.UNKNOWN }

    fun resultOf(records: List<ExitRecord>, source: Source, packageName: String, knownPids: Set<Int>, diedAtWallMs: Long): Result {
        val pick = pick(records, packageName, knownPids, diedAtWallMs)
        val death = pick.death
        return Result(death?.let(::classify), true, pick.newerUser, source, pick.match, death?.reason, death?.importance)
    }

    /** Binder first, then dumpsys. Never throws; blocks for at most the dumpsys bound. Call from the recorder's own worker only. */
    fun read(packageName: String, knownPids: Set<Int>, diedAtWallMs: Long, fakeText: String? = null): Result {
        binderRecords(packageName)?.let { return resultOf(withFake(it, packageName, fakeText), Source.BINDER, packageName, knownPids, diedAtWallMs) }
        dumpRecords(packageName)?.let { return resultOf(withFake(it, packageName, fakeText), Source.DUMPSYS, packageName, knownPids, diedAtWallMs) }
        return Result.UNREADABLE
    }

    /**
     * The debug-build proof seam (DebugFaults.Fault.OEM_EXIT_TEXT, absent in release): the app's newest exit becomes reason OTHER with
     * [fakeText] as its text, so a real `am force-stop` can be read as a phone kill on an emulator (importance 125, a foreground service). null = no change.
     */
    fun withFake(records: List<ExitRecord>, packageName: String, fakeText: String?): List<ExitRecord> {
        if (fakeText.isNullOrBlank()) return records
        val newest = records.filter { it.processName == packageName }.maxByOrNull { it.atMillis } ?: return records
        return records.map { if (it === newest) it.copy(reason = REASON_OTHER, description = fakeText, importance = FAKE_IMPORTANCE) else it }
    }

    private const val REASON_OTHER = 13
    private const val FAKE_IMPORTANCE = 125

    /** `IActivityManager.getHistoricalProcessExitReasons(pkg, 0, n, user 0)` through reflection, or null when it cannot be had. */
    private fun binderRecords(packageName: String): List<ExitRecord>? = try {
        val am = android.app.ActivityManager::class.java.getMethod("getService").invoke(null)
        val method = am?.javaClass?.methods?.firstOrNull { it.name == "getHistoricalProcessExitReasons" && it.parameterTypes.size == 4 }
        val slice = method?.invoke(am, packageName, 0, BINDER_MAX_NUM, 0)
        val list = slice?.javaClass?.getMethod("getList")?.invoke(slice) as? List<*>
        list?.filterIsInstance<android.app.ApplicationExitInfo>()?.map {
            ExitRecord(it.timestamp, it.reason, it.description, it.pid, it.processName, it.importance)
        }
    } catch (t: Throwable) {
        null
    }

    private fun dumpRecords(packageName: String): List<ExitRecord>? = try {
        val text = BoundedProcess.runText(arrayOf(DUMPSYS, "activity", "exit-info", packageName), DUMPSYS_TIMEOUT_MS, TAG)
        text?.let { parseDump(it, TimeZone.getDefault()) }?.takeIf { it.isNotEmpty() }
    } catch (t: Throwable) {
        null
    }

    private val BLOCK = Regex("""ApplicationExitInfo #\d+:""")
    private val TIMESTAMP = Regex("""timestamp=(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d+)?)""")
    private val PID = Regex("""\bpid=(\d+)""")
    private val PROCESS = Regex("""\bprocess=(\S+)""")
    private val REASON = Regex("""\breason=(\d+)""")
    private val IMPORTANCE = Regex("""\bimportance=(\d+)""")
    private const val DESCRIPTION = "description="

    /**
     * The records in `dumpsys activity exit-info <pkg>` (AOSP's ApplicationExitInfo.dump: a `timestamp= pid=` line, a `process= reason=
     * ... importance=` line, a `description=` line). A block missing its time or reason is skipped, never guessed.
     */
    fun parseDump(text: String, zone: TimeZone): List<ExitRecord> {
        val blocks = text.split(BLOCK).drop(1)
        return blocks.mapNotNull { parseBlock(it, zone) }
    }

    private fun parseBlock(block: String, zone: TimeZone): ExitRecord? {
        val lines = block.lines()
        val stampLine = lines.firstOrNull { TIMESTAMP.containsMatchIn(it) } ?: return null
        val at = parseTime(TIMESTAMP.find(stampLine)!!.groupValues[1], zone) ?: return null
        val reasonLine = lines.firstOrNull { REASON.containsMatchIn(it) && PROCESS.containsMatchIn(it) } ?: return null
        val reason = REASON.find(reasonLine)!!.groupValues[1].toIntOrNull() ?: return null
        val description = lines.firstOrNull { it.trim().startsWith(DESCRIPTION) }?.trim()?.removePrefix(DESCRIPTION)
        return ExitRecord(
            atMillis = at,
            reason = reason,
            description = description,
            pid = PID.find(stampLine)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
            processName = PROCESS.find(reasonLine)?.groupValues?.get(1),
            importance = IMPORTANCE.find(reasonLine)?.groupValues?.get(1)?.toIntOrNull(),
        )
    }

    private fun parseTime(text: String, zone: TimeZone): Long? = try {
        val withMillis = if ('.' in text) text else "$text.000"
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).apply { timeZone = zone; isLenient = false }.parse(withMillis)?.time
    } catch (e: java.text.ParseException) {
        null
    }
}
