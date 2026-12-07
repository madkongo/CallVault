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

    /** How one route went, for the log (review GP-M4): a route that gave nothing says why, with the exception class when it threw. */
    enum class Outcome { READ, EMPTY, THREW, INTERRUPTED, PACKAGE_UNRESOLVED }

    data class Attempt(val route: Source, val outcome: Outcome, val error: Throwable? = null)

    /** What one route returned: the records (null = none to use) and how it went. */
    data class Fetch(val records: List<ExitRecord>?, val attempt: Attempt)

    /** What one read says. [readable] false = neither route answered; [cause] null with [readable] true = no record fits the death. */
    data class Result(
        val cause: ExitCause?,
        val readable: Boolean,
        val newerUser: Boolean,
        val source: Source,
        val match: Match,
        val reason: Int?,
        val importance: Int?,
        /** The routes tried, in order; a failed one is logged by the caller, one line each. */
        val attempts: List<Attempt> = emptyList(),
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

    fun resultOf(records: List<ExitRecord>, source: Source, packageName: String, knownPids: Set<Int>, diedAtWallMs: Long, attempts: List<Attempt> = emptyList()): Result {
        val pick = pick(records, packageName, knownPids, diedAtWallMs)
        val death = pick.death
        return Result(death?.let(::classify), true, pick.newerUser, source, pick.match, death?.reason, death?.importance, attempts)
    }

    /** Binder first, then dumpsys. Never throws; blocks for at most the dumpsys bound. Call from the recorder's own worker only. */
    fun read(packageName: String, knownPids: Set<Int>, diedAtWallMs: Long, fakeText: String? = null): Result =
        readFrom({ binderFetch(packageName) }, { dumpFetch(packageName) }, packageName, knownPids, diedAtWallMs, fakeText)

    /** [read] over two routes given as functions (a test seam: the real ones are reflection and a process). */
    fun readFrom(binder: () -> Fetch, dump: () -> Fetch, packageName: String, knownPids: Set<Int>, diedAtWallMs: Long, fakeText: String? = null): Result {
        val first = binder()
        first.records?.let { return resultOf(withFake(it, packageName, fakeText), Source.BINDER, packageName, knownPids, diedAtWallMs, listOf(first.attempt)) }
        // A thread that was told to stop does not go on to the second route.
        if (first.attempt.outcome == Outcome.INTERRUPTED) return Result.UNREADABLE.copy(attempts = listOf(first.attempt))
        val second = dump()
        val tried = listOf(first.attempt, second.attempt)
        second.records?.let { return resultOf(withFake(it, packageName, fakeText), Source.DUMPSYS, packageName, knownPids, diedAtWallMs, tried) }
        return Result.UNREADABLE.copy(attempts = tried)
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

    /** `IActivityManager.getHistoricalProcessExitReasons(pkg, 0, n, user 0)` through reflection. Every way it can fail is an [Attempt], never silence. */
    private fun binderFetch(packageName: String): Fetch = try {
        val am = android.app.ActivityManager::class.java.getMethod("getService").invoke(null)
        val method = am?.javaClass?.methods?.firstOrNull { it.name == "getHistoricalProcessExitReasons" && it.parameterTypes.size == 4 }
        val slice = method?.invoke(am, packageName, 0, BINDER_MAX_NUM, 0)
        val list = slice?.javaClass?.getMethod("getList")?.invoke(slice) as? List<*>
        val records = list?.filterIsInstance<android.app.ApplicationExitInfo>()?.map {
            ExitRecord(it.timestamp, it.reason, it.description, it.pid, it.processName, it.importance)
        }
        Fetch(records, Attempt(Source.BINDER, if (records == null) Outcome.EMPTY else Outcome.READ))
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        Fetch(null, Attempt(Source.BINDER, Outcome.INTERRUPTED, e))
    } catch (t: Throwable) {
        Fetch(null, Attempt(Source.BINDER, Outcome.THREW, t))
    }

    private fun dumpFetch(packageName: String): Fetch = try {
        val text = BoundedProcess.runText(arrayOf(DUMPSYS, "activity", "exit-info", packageName), DUMPSYS_TIMEOUT_MS, TAG)
        val records = text?.let { parseDump(it, TimeZone.getDefault()) }?.takeIf { it.isNotEmpty() }
        Fetch(records, Attempt(Source.DUMPSYS, if (records == null) Outcome.EMPTY else Outcome.READ))
    } catch (e: InterruptedException) {
        // BoundedProcess joins its reader: an interrupt is the death watch telling this thread to stop, so it is kept, not swallowed.
        Thread.currentThread().interrupt()
        Fetch(null, Attempt(Source.DUMPSYS, Outcome.INTERRUPTED, e))
    } catch (t: Throwable) {
        Fetch(null, Attempt(Source.DUMPSYS, Outcome.THREW, t))
    }

    private val BLOCK = Regex("""ApplicationExitInfo #\d+:""")
    private val TIMESTAMP = Regex("""\btimestamp=(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d+)?)""")
    private val PID = Regex("""\bpid=(\d+)""")
    private val PROCESS_REASON = Regex("""\bprocess=(\S+)\s+reason=(\d+)""")
    private val IMPORTANCE = Regex("""\bimportance=(\d+)""")

    /** The text after `description=` up to the ` state=` / ` trace=` that AOSP prints after it on the same line (either may be missing). */
    private val DESCRIPTION = Regex("""\bdescription=(.*?)(?:\s+state=\S+)?(?:\s+trace=\S*)?\s*$""")

    /**
     * The records in `dumpsys activity exit-info <pkg>`. The layout is AOSP's `ApplicationExitInfo.dump`, confirmed against a real Android 14
     * dump (test resource exit-info/android14-emulator-settings.txt): `timestamp= pid= ...`, then `process= reason= subreason= status=`, then
     * `importance= pss= rss= description=<text> state= trace=` all on ONE line. Each field is therefore searched in its own place and not by
     * line start. A block missing its time or reason is skipped, never guessed.
     */
    fun parseDump(text: String, zone: TimeZone): List<ExitRecord> {
        val blocks = text.split(BLOCK).drop(1)
        return blocks.mapNotNull { parseBlock(it, zone) }
    }

    private fun parseBlock(block: String, zone: TimeZone): ExitRecord? {
        val at = TIMESTAMP.find(block)?.groupValues?.get(1)?.let { parseTime(it, zone) } ?: return null
        val processReason = PROCESS_REASON.find(block) ?: return null
        val reason = processReason.groupValues[2].toIntOrNull() ?: return null
        val description = block.lineSequence().mapNotNull { DESCRIPTION.find(it)?.groupValues?.get(1)?.trim() }.firstOrNull()
        return ExitRecord(
            atMillis = at,
            reason = reason,
            description = description,
            pid = PID.find(block)?.groupValues?.get(1)?.toIntOrNull() ?: 0,
            processName = processReason.groupValues[1],
            importance = IMPORTANCE.find(block)?.groupValues?.get(1)?.toIntOrNull(),
        )
    }

    private fun parseTime(text: String, zone: TimeZone): Long? = try {
        val withMillis = if ('.' in text) text else "$text.000"
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).apply { timeZone = zone; isLenient = false }.parse(withMillis)?.time
    } catch (e: java.text.ParseException) {
        null
    }
}
