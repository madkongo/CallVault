/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.data.health.CallLogReader
import com.baba.callvault.data.health.ExpectState
import com.baba.callvault.data.health.GapExpectation
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/**
 * BabApps N2-019 (designs W1-G04 §6b and W3-G07 §4.3): at BOOT_COMPLETED (after the first unlock) say how many calls started between the
 * restart and the unlock without a recording, because Android does not let CallVault start before the phone is unlocked. Only a count, and
 * only from positive evidence: the boot's wall time unmoved since the locked-boot step noted it, setup done, and a call log read that
 * finished: a bounded window ([READ_TIMEOUT_MS], [READ_ROW_CAP]) with a margin at each edge ([EDGE_MARGIN_MS]). Which calls were expected to
 * be recorded is decided by [ExpectState], the same function Home's gap sweep uses. Anything unreadable gives no claim, said in the always-on
 * log. The notice goes first and the calls are marked as seen only after it was shown, so a call nobody was told about stays visible to Home.
 *
 * Runs from [BootReceiver] on its own coroutine, not from the bring-up in [AdbConnectionService]: that service waits on Wi-Fi and can fail or be
 * refused, and a failed bring-up is exactly when the count matters.
 */
object BootUnlockGap {
    /** A boot clock that differs from the one noted at the locked boot by more than this was moved by a clock change: nothing is counted. */
    const val CLOCK_TOLERANCE_MS = 10_000L

    /** The window read stops at this many rows: more means "at least n" (told as `n+`). */
    const val READ_ROW_CAP = 200

    /** The window's edges are not claimed: a call this close to the restart or to the unlock could be on either side of it. */
    const val EDGE_MARGIN_MS = 5_000L

    /** The call-log read is cancelled after this long: a provider that does not answer is UNKNOWN, never "no calls". */
    const val READ_TIMEOUT_MS = 2_000L

    /** Answered calls shorter than this are ignored, as in the Home sweep. */
    const val MIN_ANSWERED_SECONDS = 5L

    enum class Skip { FAILED, NOT_SET_UP, RECORDING_OFF, NOTHING_EXPECTED, LOCKED_STEP_NOT_NOTED, CLOCK_MOVED, NO_CALL_LOG_PERMISSION, CALL_LOG_FAILED, CALL_LOG_TIMED_OUT, CALL_LOG_CAPPED,
        POST_NOTIFICATIONS_DENIED, NOTIFICATIONS_OFF, CHANNEL_OFF, POST_FAILED, RETRY_EXPIRED, RETRY_ABANDONED, CALLS_UNKNOWN }

    /** The calls the notice counts: answered, started between [bootWallMs] and [unlockWallMs], of a direction CallVault records, and not seen by the recorder. */
    fun missed(
        entries: List<CallLogEntry>,
        observedCallEnds: List<Long>,
        bootWallMs: Long,
        unlockWallMs: Long,
        expects: ExpectState,
    ): List<CallLogEntry> = entries
        .filter { it.startedAt >= bootWallMs + EDGE_MARGIN_MS && it.startedAt < unlockWallMs - EDGE_MARGIN_MS }
        .filter { it.durationSeconds >= MIN_ANSWERED_SECONDS }
        .filter { expects.expects(it.isIncoming) }
        .filterNot { entry ->
            val end = entry.startedAt + entry.durationSeconds * 1_000L
            observedCallEnds.any { kotlin.math.abs(it - end) <= GapExpectation.TOLERANCE_MS }
        }

    /** Whether the boot's wall time is still the one the locked-boot step noted (no clock change in between). 0 means the step noted nothing. */
    fun clockUnmoved(lockedBootWallMs: Long, bootWallMs: Long): Boolean =
        lockedBootWallMs > 0L && kotlin.math.abs(lockedBootWallMs - bootWallMs) <= CLOCK_TOLERANCE_MS

    /** Off the main thread (a call-log query, contact lookups and preference reads). Never throws; every outcome is one always-on line. */
    suspend fun run(context: Context, nowWallMs: Long = System.currentTimeMillis(), nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        runCatchingSuspend { runChecked(context, nowWallMs, nowElapsedMs) }
            .onFailure { say(context.applicationContext, SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(Skip.FAILED), Arg.failure(it))) }
    }

    private suspend fun runChecked(context: Context, nowWallMs: Long, nowElapsedMs: Long) {
        val app = context.applicationContext
        val prefs = AppPreferences(app)
        val bootWall = nowWallMs - nowElapsedMs
        val lockedWall = LockedBootMirror.lockedBootWall(app)
        sayLockedBootOutcome(app, lockedWall, bootWall)
        // The one reading of "which calls were expected to be recorded" that Home's own gap sweep uses (ExpectState), so the two cannot drift.
        val expects = ExpectState.fromPreferences(prefs)
        val skip: Skip? = when {
            !prefs.isPrivilegedTransportSetUp() -> Skip.NOT_SET_UP
            !expects.master -> Skip.RECORDING_OFF
            !expects.expects(incoming = true) && !expects.expects(incoming = false) -> Skip.NOTHING_EXPECTED
            lockedWall <= 0L -> Skip.LOCKED_STEP_NOT_NOTED
            !clockUnmoved(lockedWall, bootWall) -> Skip.CLOCK_MOVED
            !PermissionChecks.hasCallLogPermission(app) -> Skip.NO_CALL_LOG_PERMISSION
            else -> null
        }
        if (skip != null) return say(app, SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(skip)))
        // Nothing is claimed about a window too short to hold a call outside both margins.
        if (nowWallMs - EDGE_MARGIN_MS <= bootWall + EDGE_MARGIN_MS) return say(app, SafeLine.of(WdLines.BG_NONE_MISSED))
        val read = CallLogReader.entriesBetween(app, bootWall + EDGE_MARGIN_MS - 1, nowWallMs - EDGE_MARGIN_MS, READ_ROW_CAP, READ_TIMEOUT_MS)
        val rows = when (read) {
            is CallLogReader.WindowRead.Rows -> read
            is CallLogReader.WindowRead.Unknown -> return say(app, unknownLine(unknownReason(read.why), read.cause))
        }
        val store = SetupHealthStore(app)
        val candidates = missed(rows.entries, store.read().observedCallEnds, bootWall, nowWallMs, expects)
        // The user's own rules, by the same functions the live path asks: a call a rule skips is not "not recorded", a call a rule cannot be
        // checked for is not claimed either way (N2-019 r2 HIGH-1).
        val judge = BootUnlockJudge(app, prefs)
        val judged = candidates.map { it to judge.judge(it) }
        val calls = judged.filter { it.second is CallVerdict.Counted }.map { it.first }
        val skipped = judged.filter { it.second is CallVerdict.SkippedByRule }.map { it.first }
        val unknown = judged.mapNotNull { (call, verdict) -> (verdict as? CallVerdict.Unknown)?.let { call to it } }
        // Marked at once, as the live path marks a skipped call: Home's sweep knows no per-number rule and would raise them as gaps.
        if (skipped.isNotEmpty()) {
            say(app, SafeLine.of(WdLines.BG_RULE_SKIPPED, Arg.count(skipped.size)))
            markSeen(app, skipped.map { it.startedAt + it.durationSeconds * 1_000L })
        }
        unknown.groupBy({ it.second.why }, { it.first }).forEach { (why, group) ->
            say(app, SafeLine.of(WdLines.BG_RULES_UNKNOWN, Arg.count(group.size), Arg.code(why)))
        }
        // A judgement that threw says what it threw (the first one; the others are the same kind of failure).
        unknown.firstNotNullOfOrNull { it.second.cause }?.let { say(app, unknownLine(Skip.CALLS_UNKNOWN, it)) }
        // A read cut at its cap that found nothing to tell in what it read cannot say there was nothing.
        if (calls.isEmpty() && unknown.isEmpty() && rows.capped) return say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.CALL_LOG_CAPPED)))
        if (calls.isEmpty()) {
            // Said only when nothing at all was found: a skipped or unchecked call has its own line above.
            if (skipped.isEmpty() && unknown.isEmpty()) say(app, SafeLine.of(WdLines.BG_NONE_MISSED))
            return
        }
        // Told first, marked second: a notice that could not be shown (no permission) leaves the calls unmarked, so Home's own sweep still raises
        // them; and a process that dies between the two leaves a duplicate at worst, never a call nobody heard about. The ring keeps the newest
        // RING_SIZE ends, and these marks are newer than every earlier observation, so more marks than that would write the same ring.
        val notice = runCatchingSuspend { SilentFailureNotifier.noteCallsMissedBeforeUnlock(app, calls.size, rows.capped) }
            .getOrElse { SilentFailureNotifier.MissedNoticeResult.Failed(it) }
        if (notice is SilentFailureNotifier.MissedNoticeResult.Shown) {
            markSeen(app, calls.map { it.startedAt + it.durationSeconds * 1_000L })
        }
        say(app, if (rows.capped) SafeLine.of(WdLines.BG_COUNTED_CAPPED, Arg.count(calls.size)) else SafeLine.of(WdLines.BG_COUNTED, Arg.count(calls.size)))
        sayNoticeNotSeen(app, notice)
    }

    /** Why the notice could not be seen (nothing said when it was shown): the permission, the app's notifications, the channel, or what notify() threw. */
    private fun sayNoticeNotSeen(app: Context, notice: SilentFailureNotifier.MissedNoticeResult) {
        when (notice) {
            SilentFailureNotifier.MissedNoticeResult.Shown -> Unit
            is SilentFailureNotifier.MissedNoticeResult.Blocked -> say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(when (notice.why) {
                SilentFailureNotifier.NoticeBlock.PERMISSION_DENIED -> Skip.POST_NOTIFICATIONS_DENIED
                SilentFailureNotifier.NoticeBlock.NOTIFICATIONS_OFF -> Skip.NOTIFICATIONS_OFF
                SilentFailureNotifier.NoticeBlock.CHANNEL_OFF -> Skip.CHANNEL_OFF
            })))
            is SilentFailureNotifier.MissedNoticeResult.Failed -> say(app, unknownLine(Skip.POST_FAILED, notice.cause))
        }
    }

    /** An unknown outcome as one typed line: with the failure class and our first frame when there was a failure behind it, never `e.message`. */
    private fun unknownLine(why: Skip, cause: Throwable?): SafeLine =
        if (cause != null) SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(why), Arg.failure(cause)) else SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(why))

    /**
     * Marks the calls whose ends are [ends] as seen by the recorder (so Home does not raise them), newest first, at most the ring. A mark that
     * fails does not stop the rest, and says how many failed and why in one line: a call left unmarked may be raised by Home as well (a duplicate).
     */
    internal fun markSeen(context: Context, ends: List<Long>, observe: (Long) -> Unit = SetupHealthStore(context.applicationContext)::observeCall) {
        var failed = 0
        var firstFailure: Exception? = null
        ends.sortedDescending().take(SetupHealthStore.RING_SIZE).forEach { end ->
            try { observe(end) } catch (e: Exception) { failed++; if (firstFailure == null) firstFailure = e }
        }
        firstFailure?.let { say(context.applicationContext, SafeLine.of(WdLines.BG_MARKS_FAILED, Arg.count(failed), Arg.count(ends.size), Arg.failure(it))) }
    }

    private fun unknownReason(why: CallLogReader.WindowUnknown): Skip = when (why) {
        CallLogReader.WindowUnknown.NO_PERMISSION -> Skip.NO_CALL_LOG_PERMISSION
        CallLogReader.WindowUnknown.TIMED_OUT -> Skip.CALL_LOG_TIMED_OUT
        CallLogReader.WindowUnknown.FAILED -> Skip.CALL_LOG_FAILED
    }

    /**
     * What the locked-boot step left behind, said once after the unlock: posted, or why not (a failure class, the flag off, notifications off, the
     * step never ran). An outcome of an earlier boot (a clock that moved, or none noted) is not claimed: it reads [LockedBootMirror.Outcome.NOT_RUN].
     * Always read, so the file is reset for the next boot.
     */
    internal fun sayLockedBootOutcome(context: Context, lockedWallMs: Long, bootWallMs: Long) {
        val noted = LockedBootMirror.takeOutcome(context)
        val outcome = if (clockUnmoved(lockedWallMs, bootWallMs)) noted else LockedBootMirror.Outcome.NOT_RUN
        say(
            context,
            if (outcome == LockedBootMirror.Outcome.POSTED) SafeLine.of(WdLines.BG_NOTICE_POSTED)
            else SafeLine.of(WdLines.BG_NOTICE_NOT_POSTED, Arg.code(outcome)),
        )
    }

    /** The boot broadcast was released at its deadline while the count was still running (a provider that ignores its cancellation): said once, always on. */
    fun sayHoldReleased(context: Context) =
        say(context.applicationContext, SafeLine.of(WdLines.BG_HOLD_RELEASED))

    private fun say(context: Context, line: SafeLine) {
        runCatching { UsbDebuggingEvents.record(context, line) }
    }
}
