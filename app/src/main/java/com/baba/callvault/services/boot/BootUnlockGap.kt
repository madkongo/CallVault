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
import com.baba.callvault.services.call.RuleDoubt
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import com.baba.callvault.utils.safelog.templates.WdLines
import com.baba.callvault.ProcessScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
        POST_NOTIFICATIONS_DENIED, NOTIFICATIONS_OFF, CHANNEL_OFF, POST_FAILED, RETRY_EXPIRED, RETRY_ABANDONED, CALLS_UNKNOWN, RETRY_NOT_SAVED, NOTICE_RECORD_NOT_SAVED, NOTICE_RECORD_BUSY, NOTICE_TOO_OLD }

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

    /** How the judge of a try is built (a test hands in one that fails). */
    internal fun interface JudgeFactory { operator fun invoke(context: Context, prefs: AppPreferences): BootUnlockJudge }

    /** Wait before a count that could not be finished is tried again in the running process: after the boot storm, never inside the boot hold. */
    const val RETRY_DELAY_MS = 2 * 60 * 1_000L

    /** What a try leans on that a test replaces: the judge, the scope and delay of the in-process retry, and the wall clock it reads. */
    internal class Hooks(
        val judgeFor: JudgeFactory = JudgeFactory { c, p -> BootUnlockJudge(c, p) },
        val retryScope: CoroutineScope = ProcessScope.scope,
        val retryDelayMs: Long = RETRY_DELAY_MS,
        val wallClock: () -> Long = System::currentTimeMillis,
        val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
        /** The overall budget of judging one window's calls, and the clock it is read on (a test ticks it). */
        val judgeBudgetMs: Long = JUDGE_BUDGET_MS,
        val judgeClock: () -> Long = SystemClock::elapsedRealtime,
    )

    /** Judging one window's calls (a contacts lookup of up to 2 s each, serial, under the gate) stops after this long: about seven lookups that all run into their bound. */
    const val JUDGE_BUDGET_MS = 15_000L

    /** Tries of one window: the count itself, then one more at the next start of the app. */
    private const val MAX_ATTEMPTS = 2

    /** A count that could not be finished is tried once more for this long after its window ended; later it is dropped, and that is said. */
    const val RETRY_MAX_AGE_MS = 3 * 24 * 60 * 60 * 1_000L

    /** One count (or retry) at a time in this process: two windows must never write the one pending record or the one notice together. */
    private val gate = Mutex()

    /** How one try of a window ended: it reached a conclusion, or it did not and [why] says what is left (the window is then tried again, once). */
    private sealed interface Outcome {
        data object Settled : Outcome
        data class Unsettled(val why: Skip, val toldEnds: List<Long>, val skippedEnds: List<Long>) : Outcome
    }

    /**
     * Off the main thread (a call-log query, contact lookups and preference reads). Never throws; every outcome is one always-on line. The fresh
     * count goes first and alone: an older window that never finished is kept beside it (see [UnlockCountPending]) and retried by [retryPending]
     * after the delay, so a retry can never eat the boot hold.
     */
    internal suspend fun run(
        context: Context,
        nowWallMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        hooks: Hooks = Hooks(),
    ) {
        val app = context.applicationContext
        gate.withLock {
            // First: the notice of an earlier restart that this restart cleared, worded with its own date, before the fresh count writes its record (N2-019 r3 LEFT-1).
            runCatchingSuspend { rePostClearedNotice(app, nowWallMs - nowElapsedMs, nowWallMs) }
                .onFailure { say(app, SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(Skip.FAILED), Arg.failure(it))) }
            runCatchingSuspend { runChecked(app, nowWallMs, nowElapsedMs, hooks) }
                .onFailure { say(app, SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(Skip.FAILED), Arg.failure(it))) }
        }
    }

    /**
     * Tries every count that could not be finished once more, oldest first, over the window it first saw, with today's settings (N2-019 r2
     * MEDIUM-1). Nothing pending: nothing is read and nothing is said. A second failure is final and said with its reason; a window older than
     * [RETRY_MAX_AGE_MS], or one that a process death left mid-retry, is dropped, said. Never throws.
     */
    internal suspend fun retryPending(context: Context, nowWallMs: Long = System.currentTimeMillis(), hooks: Hooks = Hooks()) {
        val app = context.applicationContext
        gate.withLock {
            val pending = UnlockCountPending.readAll(app)
            if (pending.isEmpty()) return@withLock
            // Before any retry writes its own record, as a fresh count does.
            runCatchingSuspend { rePostClearedNotice(app, nowWallMs - hooks.elapsedClock(), nowWallMs) }
                .onFailure { say(app, SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(Skip.FAILED), Arg.failure(it))) }
            pending.forEach { retryLocked(app, it, nowWallMs, hooks) }
        }
    }

    /** Earliest wall time taken as a synced clock (2020-01-01): anything before it is a clock that was not set yet. */
    private const val SANE_CLOCK_FLOOR_MS = 1_577_836_800_000L

    /**
     * True only when the notice is OLDER than [REPOST_MAX_AGE_MS] by two clock readings that agree (the notice's own stamp and its boot) and
     * no reading is doubtful: no stamp (an older record), a stamp in the future, a stamp or now before a synced clock, or a stamp before
     * its own boot. Any doubt keeps the notice.
     */
    internal fun confidentlyTooOld(record: UnlockToldRecord.Record, currentBootWall: Long, nowWallMs: Long): Boolean {
        val stamp = record.postedAtWallMs
        val doubtful = stamp <= 0L || stamp > nowWallMs || stamp < SANE_CLOCK_FLOOR_MS || nowWallMs < SANE_CLOCK_FLOOR_MS ||
            stamp < record.bootWallMs - CLOCK_TOLERANCE_MS
        if (doubtful) return false
        return nowWallMs - stamp > REPOST_MAX_AGE_MS && currentBootWall - record.bootWallMs > REPOST_MAX_AGE_MS
    }

    /** An earlier boot's notice is posted once more only within this age; longer ago it is dropped, not shown. */
    internal const val REPOST_MAX_AGE_MS = 30L * 24 * 3_600_000L

    internal fun sameBoot(a: Long, b: Long) = kotlin.math.abs(a - b) <= CLOCK_TOLERANCE_MS

    /**
     * A restart clears every notification, while the calls the notice told stay marked as seen (so Home does not raise them twice): a restart before
     * the user looked would lose them. The record of the last notice ([UnlockToldRecord]) of an EARLIER boot is therefore posted once more, worded
     * with the date of the restart it is about (never as if it were about this one), beside this boot's own notice, and then dropped at the next boot.
     * A notice the user swiped or tapped has no record any more ([MissedNoticeSeen]). Nothing is said while recording is switched off or not set up:
     * the record is kept for a boot when it is on again.
     */
    private fun rePostClearedNotice(app: Context, bootWall: Long, nowWallMs: Long) {
        val record = UnlockToldRecord.read(app) ?: return
        if (sameBoot(record.bootWallMs, bootWall)) return
        if (record.reposted) return UnlockToldRecord.clear(app)
        // An age cap (#262): a notice about a restart long ago is not news. The age is the NOTICE's own (its record stamp), and the notice
        // is kept whenever the clock is in doubt: only a confident "older than the cap" drops it, never a wrong pre-sync clock.
        if (confidentlyTooOld(record, bootWall, nowWallMs)) {
            UnlockToldRecord.clear(app)
            return say(app, SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(Skip.NOTICE_TOO_OLD)))
        }
        val prefs = AppPreferences(app)
        val expects = ExpectState.fromPreferences(prefs)
        val off = when {
            !prefs.isPrivilegedTransportSetUp() -> Skip.NOT_SET_UP
            !expects.master -> Skip.RECORDING_OFF
            !expects.expects(incoming = true) && !expects.expects(incoming = false) -> Skip.NOTHING_EXPECTED
            else -> null
        }
        if (off != null) return say(app, SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(off)))
        val notice = SilentFailureNotifier.noteCallsMissedBeforeUnlock(
            app, record.total, record.capped,
            earlierRestartWallMs = record.aboutBootWallMs,
            contentIntent = MissedNoticeSeen.openIntent(app, bootWall, record.aboutBootWallMs),
            deleteIntent = MissedNoticeSeen.swipeIntent(app, bootWall, record.aboutBootWallMs),
        )
        if (notice !is SilentFailureNotifier.MissedNoticeResult.Shown) {
            // Kept: the next boot tries again.
            return say(app, unknownLine(noticeNotSeen(notice) ?: Skip.POST_FAILED, (notice as? SilentFailureNotifier.MissedNoticeResult.Failed)?.cause))
        }
        say(app, SafeLine.of(WdLines.BG_NOTICE_REPOSTED, Arg.count(record.total)))
        if (!UnlockToldRecord.write(app, record.copy(bootWallMs = bootWall, reposted = true))) say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.NOTICE_RECORD_NOT_SAVED)))
    }

    /**
     * Schedules [retryPending] after [Hooks.retryDelayMs] on the process scope (a coroutine, no thread of its own). Called at every start of the
     * app's main process, and again when a try ends without a conclusion, so a count that failed is tried again while the process lives on (the
     * keep-alive holds it for days) and not only at its next start (N2-019 r3 MEDIUM-A). The delay keeps a retry behind the fresh count of a boot.
     */
    internal fun scheduleRetry(context: Context, hooks: Hooks = Hooks()) {
        val app = context.applicationContext
        hooks.retryScope.launch {
            // Nothing pending (the usual app start): nothing waits, nothing is parked for the delay.
            if (UnlockCountPending.readAll(app).isEmpty()) return@launch
            delay(hooks.retryDelayMs)
            runCatchingSuspend { retryPending(app, hooks.wallClock(), hooks) }
                .onFailure { say(app, SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(Skip.FAILED), Arg.failure(it))) }
        }
    }

    private suspend fun retryLocked(app: Context, pending: UnlockCountPending.Window, nowWallMs: Long, hooks: Hooks) {
        if (pending.attempt >= MAX_ATTEMPTS) {
            UnlockCountPending.clear(app, pending)
            return say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.RETRY_ABANDONED)))
        }
        if (nowWallMs - pending.unlockWallMs > RETRY_MAX_AGE_MS) {
            UnlockCountPending.clear(app, pending)
            return say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.RETRY_EXPIRED)))
        }
        // The try is written down first: a process that dies inside it leaves "tried twice", never a window that is retried for ever.
        val tried = pending.copy(attempt = pending.attempt + 1)
        keepOrSay(app, tried)
        runCatchingSuspend {
            val prefs = AppPreferences(app)
            val expects = ExpectState.fromPreferences(prefs)
            val skip = gateSkip(app, prefs, expects, lockedAndBootWall = null)
            if (skip != null) {
                UnlockCountPending.clear(app, tried)
                say(app, SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(skip)))
            } else {
                count(app, prefs, expects, tried, nowWallMs - hooks.elapsedClock(), hooks)
            }
        }.onFailure { say(app, SafeLine.of(WdLines.BG_COUNT_FAILED, Arg.code(Skip.FAILED), Arg.failure(it))) }
    }

    /** What stops a count from claiming anything, or null. [lockedAndBootWall] is the locked-boot note and this boot's wall time; null on a retry (that check passed at the first try). */
    private fun gateSkip(app: Context, prefs: AppPreferences, expects: ExpectState, lockedAndBootWall: Pair<Long, Long>?): Skip? = when {
        !prefs.isPrivilegedTransportSetUp() -> Skip.NOT_SET_UP
        !expects.master -> Skip.RECORDING_OFF
        !expects.expects(incoming = true) && !expects.expects(incoming = false) -> Skip.NOTHING_EXPECTED
        lockedAndBootWall != null && lockedAndBootWall.first <= 0L -> Skip.LOCKED_STEP_NOT_NOTED
        lockedAndBootWall != null && !clockUnmoved(lockedAndBootWall.first, lockedAndBootWall.second) -> Skip.CLOCK_MOVED
        !PermissionChecks.hasCallLogPermission(app) -> Skip.NO_CALL_LOG_PERMISSION
        else -> null
    }

    private suspend fun runChecked(app: Context, nowWallMs: Long, nowElapsedMs: Long, hooks: Hooks) {
        val prefs = AppPreferences(app)
        val bootWall = nowWallMs - nowElapsedMs
        val lockedWall = LockedBootMirror.lockedBootWall(app)
        sayLockedBootOutcome(app, lockedWall, bootWall)
        // The one reading of "which calls were expected to be recorded" that Home's own gap sweep uses (ExpectState), so the two cannot drift.
        val expects = ExpectState.fromPreferences(prefs)
        val skip = gateSkip(app, prefs, expects, lockedWall to bootWall)
        if (skip != null) return say(app, SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(skip)))
        // Nothing is claimed about a window too short to hold a call outside both margins.
        if (nowWallMs - EDGE_MARGIN_MS <= bootWall + EDGE_MARGIN_MS) return say(app, SafeLine.of(WdLines.BG_NONE_MISSED))
        count(app, prefs, expects, UnlockCountPending.Window(bootWall, nowWallMs, attempt = 1), bootWall, hooks)
    }

    /**
     * One try of [window]. The window is written down BEFORE anything is read, and cleared only when the count reaches a conclusion (calls told,
     * none found, or a skip that no later try could change): whatever else happens (a failed read, a notice nobody could see, a call that could not
     * be judged, a hung provider, a dead process) leaves it for the next start. The second try that still cannot finish is final, said with why.
     */
    private suspend fun count(app: Context, prefs: AppPreferences, expects: ExpectState, window: UnlockCountPending.Window, currentBootWall: Long, hooks: Hooks) {
        keepOrSay(app, window)
        when (val outcome = countOnce(app, prefs, expects, window, currentBootWall, hooks)) {
            Outcome.Settled -> UnlockCountPending.clear(app, window)
            is Outcome.Unsettled -> if (window.attempt >= MAX_ATTEMPTS) {
                UnlockCountPending.clear(app, window)
                say(app, SafeLine.of(WdLines.BG_RETRY_FINAL, Arg.code(outcome.why)))
            } else {
                keepOrSay(app, window.copy(toldEnds = outcome.toldEnds, skippedEnds = outcome.skippedEnds))
                say(app, SafeLine.of(WdLines.BG_RETRY_QUEUED, Arg.code(outcome.why)))
                // Not only at the next start of the app: the process that just failed may live for days.
                scheduleRetry(app, hooks)
            }
        }
    }

    private fun keepOrSay(app: Context, window: UnlockCountPending.Window) {
        val kept = UnlockCountPending.keep(app, window)
        if (!kept.saved) say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.RETRY_NOT_SAVED)))
        // A window pushed out by a newer one is dropped, and that is said (never unsaid).
        repeat(kept.evicted) { say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.RETRY_EXPIRED))) }
    }

    private suspend fun countOnce(app: Context, prefs: AppPreferences, expects: ExpectState, window: UnlockCountPending.Window, currentBootWall: Long, hooks: Hooks): Outcome {
        val bootWall = window.bootWallMs
        val unlockWall = window.unlockWallMs
        val toldBefore = window.toldEnds
        val read = CallLogReader.entriesBetween(app, bootWall + EDGE_MARGIN_MS - 1, unlockWall - EDGE_MARGIN_MS, READ_ROW_CAP, READ_TIMEOUT_MS)
        val rows = when (read) {
            is CallLogReader.WindowRead.Rows -> read
            is CallLogReader.WindowRead.Unknown -> {
                val why = unknownReason(read.why)
                say(app, unknownLine(why, read.cause))
                return Outcome.Unsettled(why, toldBefore, window.skippedEnds)
            }
        }
        // Calls told at an earlier try are skipped by their own ends, not by the ring: more than a ring of newer calls may have pushed their marks out.
        // The ring also holds this window's own marks (the ends told at an earlier try): they must not hide a NEIGHBOUR call within the ring's 90 s tolerance, so
        // they are taken out of it and the told calls are skipped by their exact end instead (N2-019 r4: a retry of calls the budget left unjudged).
        val skippedBefore = window.skippedEnds
        val observedByRecorder = SetupHealthStore(app).read().observedCallEnds.filterNot { it in toldBefore || it in skippedBefore }
        val candidates = missed(rows.entries, observedByRecorder, bootWall, unlockWall, expects)
            .filterNot { (it.startedAt + it.durationSeconds * 1_000L) in toldBefore }
        // The user's own rules, by the same functions the live path asks: a call a rule skips is not "not recorded", a call a rule cannot be
        // checked for is not claimed either way (N2-019 r2 HIGH-1).
        val judge = hooks.judgeFor(app, prefs)
        // One budget for the whole serial loop (each lookup is bounded, N of them are not): what it leaves unjudged is UNKNOWN, said with its cause, and
        // counted by the retry (its told ends are kept, so no call is told twice).
        val judgeStart = hooks.judgeClock()
        val judged = candidates.map { call ->
            call to if (hooks.judgeClock() - judgeStart >= hooks.judgeBudgetMs) CallVerdict.Unknown(RuleDoubt.JUDGE_OUT_OF_TIME) else judge.judge(call)
        }
        val calls = judged.filter { it.second is CallVerdict.Counted }.map { it.first }
        val skipped = judged.filter { it.second is CallVerdict.SkippedByRule }.map { it.first }
        // The ends of the calls a rule skipped are kept beside the told ones: their marks are ours, so a retry takes them out of the ring and judges them again.
        val skippedAll = (skippedBefore + skipped.map { it.startedAt + it.durationSeconds * 1_000L }).distinct()
        val doubtful = judged.mapNotNull { (it.second as? CallVerdict.Counted)?.doubts }.flatten()
        val unknown = judged.mapNotNull { (call, verdict) -> (verdict as? CallVerdict.Unknown)?.let { call to it } }
        // Marked at once, as the live path marks a skipped call: Home's sweep knows no per-number rule and would raise them as gaps.
        if (skipped.isNotEmpty()) {
            say(app, SafeLine.of(WdLines.BG_RULE_SKIPPED, Arg.count(skipped.size)))
            markSeen(app, skipped.map { it.startedAt + it.durationSeconds * 1_000L })
        }
        doubtful.groupingBy { it }.eachCount().forEach { (why, n) -> say(app, SafeLine.of(WdLines.BG_COUNTED_IN_DOUBT, Arg.count(n), Arg.code(why))) }
        unknown.groupBy({ it.second.why }, { it.first }).forEach { (why, group) ->
            say(app, SafeLine.of(WdLines.BG_RULES_UNKNOWN, Arg.count(group.size), Arg.code(why)))
        }
        // A judgement that threw says what it threw (the first one; the others are the same kind of failure).
        unknown.firstNotNullOfOrNull { it.second.cause }?.let { say(app, unknownLine(Skip.CALLS_UNKNOWN, it)) }
        // A read cut at its cap that found nothing to tell in what it read cannot say there was nothing.
        if (calls.isEmpty() && unknown.isEmpty() && rows.capped) {
            say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.CALL_LOG_CAPPED)))
            return Outcome.Unsettled(Skip.CALL_LOG_CAPPED, toldBefore, skippedAll)
        }
        if (calls.isEmpty()) {
            // Said only when nothing at all was found: a skipped or unchecked call has its own line above.
            if (skipped.isEmpty() && unknown.isEmpty()) say(app, SafeLine.of(WdLines.BG_NONE_MISSED))
            return if (unknown.isEmpty()) Outcome.Settled else Outcome.Unsettled(Skip.CALLS_UNKNOWN, toldBefore, skippedAll)
        }
        // Told first, marked second: a notice that nobody could see (no permission, notifications or the channel off) leaves the calls unmarked, so
        // the next try and Home's own sweep still have them; and a process that dies between the two leaves a duplicate at worst, never a call
        // nobody heard about. The ring keeps the newest RING_SIZE ends, and these marks are newer than every earlier observation, so more marks
        // than that would write the same ring. The notice is replaced by a retry, so its total holds the calls told before (kept by their ends) and these.
        val callEnds = calls.map { it.startedAt + it.durationSeconds * 1_000L }
        val toldAll = toldBefore + callEnds
        // This window's own calls only: an earlier restart's total is never added into this one's number (its notice is posted apart, worded with its date).
        // A window of an EARLIER restart (a retry in a later boot) is worded with that restart's date and posted beside a notice of the current one.
        val earlierRestart = bootWall.takeIf { !sameBoot(it, currentBootWall) }
        val existing = UnlockToldRecord.read(app)
        val sameNotice = existing != null && sameBoot(existing.bootWallMs, currentBootWall) && sameBoot(existing.aboutBootWallMs, bootWall)
        // The one record belongs to the notice on screen now: another restart's live notice is not overwritten (that notice would lose its record); one that was
        // already said a second time has no use for it.
        val busy = existing != null && !sameNotice && !existing.reposted && sameBoot(existing.bootWallMs, currentBootWall)
        val toldTotal = toldAll.size
        val capped = rows.capped || (sameNotice && existing?.capped == true)
        val notice = runCatchingSuspend {
            SilentFailureNotifier.noteCallsMissedBeforeUnlock(
                app, toldTotal, capped,
                earlierRestartWallMs = earlierRestart,
                contentIntent = MissedNoticeSeen.openIntent(app, currentBootWall, bootWall),
                deleteIntent = MissedNoticeSeen.swipeIntent(app, currentBootWall, bootWall),
            )
        }.getOrElse { SilentFailureNotifier.MissedNoticeResult.Failed(it) }
        val shown = notice is SilentFailureNotifier.MissedNoticeResult.Shown
        // The record first, the marks second: a call is marked as seen only once a reboot cannot lose what was said about it. A record that cannot be
        // written (or whose place is taken by another live notice) leaves the calls unmarked (Home may raise them as well: a duplicate at worst).
        val recorded = shown && !busy && UnlockToldRecord.write(app, UnlockToldRecord.Record(currentBootWall, toldTotal, capped, reposted = false, aboutBootWallMs = bootWall, postedAtWallMs = hooks.wallClock()))
        if (shown && busy) say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.NOTICE_RECORD_BUSY)))
        if (shown && !busy && !recorded) say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.NOTICE_RECORD_NOT_SAVED)))
        if (recorded) markSeen(app, callEnds)
        say(app, if (rows.capped) SafeLine.of(WdLines.BG_COUNTED_CAPPED, Arg.count(calls.size)) else SafeLine.of(WdLines.BG_COUNTED, Arg.count(calls.size)))
        val notSeen = noticeNotSeen(notice)
        if (notSeen != null) say(app, unknownLine(notSeen, (notice as? SilentFailureNotifier.MissedNoticeResult.Failed)?.cause))
        return when {
            notSeen != null -> Outcome.Unsettled(notSeen, toldBefore, skippedAll)
            unknown.isNotEmpty() -> Outcome.Unsettled(Skip.CALLS_UNKNOWN, toldAll, skippedAll)
            else -> Outcome.Settled
        }
    }

    /** Why the notice could not be seen (null when it was shown): the permission, the app's notifications, the channel, or what notify() threw. */
    private fun noticeNotSeen(notice: SilentFailureNotifier.MissedNoticeResult): Skip? = when (notice) {
        SilentFailureNotifier.MissedNoticeResult.Shown -> null
        is SilentFailureNotifier.MissedNoticeResult.Failed -> Skip.POST_FAILED
        is SilentFailureNotifier.MissedNoticeResult.Blocked -> when (notice.why) {
            SilentFailureNotifier.NoticeBlock.PERMISSION_DENIED -> Skip.POST_NOTIFICATIONS_DENIED
            SilentFailureNotifier.NoticeBlock.NOTIFICATIONS_OFF -> Skip.NOTIFICATIONS_OFF
            SilentFailureNotifier.NoticeBlock.CHANNEL_OFF -> Skip.CHANNEL_OFF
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
        say(context, lockedOutcomeLine(context, outcome))
    }

    /**
     * BabApps #538: the locked-boot broadcast can arrive AFTER this count has read the file (Android 14+ delivers it per process), so the outcome is
     * said once more by the ready step ([StartupNotices.onRecorderReady]): only an outcome that is on record for THIS boot (the locked-boot wall clock
     * matches), and nothing for a boot where it never arrived. Reading resets it, so the next boot cannot repeat it and the count's own read cannot lose it.
     */
    internal fun sayLateLockedBootOutcome(context: Context, bootWallMs: Long) {
        if (!clockUnmoved(LockedBootMirror.lockedBootWall(context), bootWallMs)) return
        val noted = LockedBootMirror.takeOutcome(context)
        if (noted == LockedBootMirror.Outcome.NOT_RUN) return
        say(context, lockedOutcomeLine(context, noted))
    }

    private fun lockedOutcomeLine(context: Context, outcome: LockedBootMirror.Outcome): SafeLine {
        val receivedSeconds = (LockedBootMirror.receivedAtUptimeMs(context).coerceAtLeast(0L)) / 1000
        return when (outcome) {
            LockedBootMirror.Outcome.POSTED -> SafeLine.of(WdLines.BG_NOTICE_POSTED)
            LockedBootMirror.Outcome.SKIPPED_ALREADY_UNLOCKED -> SafeLine.of(SystemLines.BG_LOCKED_LATE_SKIPPED, Arg.seconds(receivedSeconds))
            LockedBootMirror.Outcome.POSTED_THEN_WITHDRAWN -> SafeLine.of(SystemLines.BG_LOCKED_LATE_WITHDRAWN, Arg.seconds(receivedSeconds))
            else -> SafeLine.of(WdLines.BG_NOTICE_NOT_POSTED, Arg.code(outcome))
        }
    }

    /** The boot broadcast was released at its deadline while the count was still running (a provider that ignores its cancellation): said once, always on. */
    fun sayHoldReleased(context: Context) =
        say(context.applicationContext, SafeLine.of(WdLines.BG_HOLD_RELEASED))

    internal fun say(context: Context, line: SafeLine) {
        runCatching { UsbDebuggingEvents.record(context, line) }
    }
}
