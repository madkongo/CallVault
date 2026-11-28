/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * Background-work gaps (G16 §5.3, #344): OnePlus' OplusHansManager froze the retention job for 816, 893 and 138 s on the OP9. Always
 * on, one instance per worker run.
 *
 * [tick] is called once per item. A gap of more than [GAP_MS] between two ticks of the same pass writes
 * `bg gap: worker=<retention|sync> phase=<p> gap_ms=<e> awake_ms=<u> in_call_ms=<c> class=<awake|asleep|mixed> approx=yes`:
 * - `gap_ms` is the elapsedRealtime delta, `awake_ms` the uptimeMillis delta (uptime stops while the phone sleeps);
 * - `in_call_ms` is the time spent inside provider calls since the last tick ([timed], [TimedCopier]): approximate, as labelled;
 * - `awake` means awake_ms >= 0.8 x gap, `asleep` means < 0.2 x gap, anything else is `mixed`.
 * At most [MAX_LINES] lines per run, then one summary from [finish].
 *
 * An awake gap of [FREEZE_GAP_MS] or more with `in_call_ms` under half the gap is a measured freeze: `freeze_seen_<worker>` is set to
 * now (a plain pref, refreshed by each such gap). It only chooses foreground work for [FREEZE_TTL_MS] ([freezeRecent]); it never
 * stops, skips or shortens anything. Every method here is observation only and never throws.
 */
class WorkerGapLog private constructor(
    private val worker: String,
    private val sink: (String) -> Unit,
    /** BabApps #484 (S1): when set, the lines go to it as [SafeLine]s and [sink] is never called. The String sink goes at the retention batch (S2). */
    private val typedSink: ((SafeLine) -> Unit)?,
    private val freeze: FreezeStore,
    private val elapsed: () -> Long,
    private val uptime: () -> Long,
    private val wall: () -> Long,
) {

    @LegacyAlwaysOnLine
    constructor(
        worker: String,
        sink: (String) -> Unit,
        freeze: FreezeStore,
        elapsed: () -> Long = SystemClock::elapsedRealtime,
        uptime: () -> Long = SystemClock::uptimeMillis,
        wall: () -> Long = System::currentTimeMillis,
    ) : this(worker, sink, null, freeze, elapsed, uptime, wall)

    /** Where `freeze_seen_<worker>` is kept. */
    interface FreezeStore {
        fun seenAt(worker: String): Long?
        fun mark(worker: String, at: Long)
    }

    @Volatile private var lastPhase: String? = null
    @Volatile private var lastElapsed = -1L
    @Volatile private var lastUptime = -1L
    @Volatile private var providerMs = 0L
    @Volatile private var gaps = 0
    @Volatile private var logged = 0
    @Volatile private var longest = 0L

    /** One item starts in [phase]: the time since the previous item is judged. Never throws, never changes the caller's flow. */
    fun tick(phase: String) {
        runCatching {
            val e = elapsed()
            val u = uptime()
            // Only gaps between two items of the SAME pass are judged (round 2, M2): the work between passes (a cap pass's set-up,
            // the untracked filters) is CallVault's own, not a freeze, and starts the new pass's baseline instead.
            if (lastElapsed >= 0L && phase == lastPhase) judge(phase, e - lastElapsed, u - lastUptime, providerMs)
            lastPhase = phase
            lastElapsed = e
            lastUptime = u
            providerMs = 0L
        }
    }

    private fun judge(phase: String, gapMs: Long, awakeMs: Long, inCallMs: Long) {
        if (gapMs <= GAP_MS) return
        gaps++
        longest = maxOf(longest, gapMs)
        val cls = classOf(gapMs, awakeMs)
        if (logged < MAX_LINES) {
            logged++
            runCatching {
                val typed = typedSink
                if (typed != null) typed(gapLine(phase, gapMs, awakeMs, inCallMs, cls))
                else sink("bg gap: worker=$worker phase=$phase gap_ms=$gapMs awake_ms=$awakeMs in_call_ms=$inCallMs class=$cls approx=yes")
            }
        }
        // A measured freeze: awake (not a phone asleep), long, and not spent waiting on a provider call.
        if (cls == AWAKE && gapMs >= FREEZE_GAP_MS && inCallMs < gapMs / 2) runCatching { freeze.mark(worker, wall()) }
    }

    /** The worker's name as a word: the two names [WorkerGapLog] is made with; any other reads `<worker>`. */
    private fun workerWord(): Arg = Arg.line(
        SafeLine.of(
            when (worker) {
                "retention" -> DriveLines.GAP_W_RETENTION
                "sync" -> DriveLines.GAP_W_SYNC
                else -> DriveLines.GAP_W_OTHER
            },
        ),
    )

    /** One gap line: the phases are the five the workers tick with plus the move proof's `proof`; the class is [classOf]'s three words. */
    private fun gapLine(phase: String, gapMs: Long, awakeMs: Long, inCallMs: Long, cls: String): SafeLine {
        val phaseWord = when (phase) {
            "age" -> DriveLines.GAP_P_AGE
            "cap" -> DriveLines.GAP_P_CAP
            "untracked_device" -> DriveLines.GAP_P_UNTRACKED_DEVICE
            "untracked_drive" -> DriveLines.GAP_P_UNTRACKED_DRIVE
            "copy" -> DriveLines.GAP_P_COPY
            "proof" -> DriveLines.GAP_P_PROOF
            else -> DriveLines.GAP_P_OTHER
        }
        val classWord = when (cls) {
            AWAKE -> DriveLines.GAP_C_AWAKE
            "asleep" -> DriveLines.GAP_C_ASLEEP
            else -> DriveLines.GAP_C_MIXED
        }
        return SafeLine.of(
            DriveLines.GAP_LINE, workerWord(), Arg.line(SafeLine.of(phaseWord)), Arg.ms(gapMs), Arg.ms(awakeMs), Arg.ms(inCallMs), Arg.line(SafeLine.of(classWord)),
        )
    }

    /** When a provider call starts (for [timed]); never throws. */
    fun providerStart(): Long = runCatching { elapsed() }.getOrDefault(-1L)

    /** A provider call that started at [startedAt] has ended; never throws. */
    fun providerEnd(startedAt: Long) {
        if (startedAt < 0L) return
        runCatching { providerMs += (elapsed() - startedAt).coerceAtLeast(0L) }
    }

    /** Runs [block] (one provider call), counting its time into `in_call_ms`. The block's result and exceptions pass through unchanged. */
    inline fun <T> timed(block: () -> T): T {
        val t0 = providerStart()
        try {
            return block()
        } finally {
            providerEnd(t0)
        }
    }

    /**
     * The run ended: the summary if any line was held back. The time after the last item (the orphaned-sidecar clean-up) is never
     * judged (round 2, M2). Never throws.
     */
    fun finish() {
        if (gaps > logged) {
            runCatching {
                val typed = typedSink
                if (typed != null) {
                    typed(SafeLine.of(DriveLines.GAP_SUMMARY, workerWord(), Arg.count(gaps), Arg.count(logged), Arg.count(gaps - logged), Arg.ms(longest)))
                } else sink("bg gap: worker=$worker summary gaps=$gaps logged=$logged held_back=${gaps - logged} longest_ms=$longest")
            }
        }
    }

    /** `freeze_seen_<worker>` in a plain preference file of its own: a fact about the phone, never exported, never a control flag. */
    class PrefsFreezeStore(context: Context) : FreezeStore {
        private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        override fun seenAt(worker: String): Long? = prefs.getLong(KEY_PREFIX + worker, -1L).takeIf { it > 0L }
        override fun mark(worker: String, at: Long) { prefs.edit().putLong(KEY_PREFIX + worker, at).apply() }
    }

    companion object {
        /** A gap log whose lines are [SafeLine]s (BabApps #484): the form the sweep uses; the String form stays for the retention worker until its batch. */
        fun typed(
            worker: String,
            sink: (SafeLine) -> Unit,
            freeze: FreezeStore,
            elapsed: () -> Long = SystemClock::elapsedRealtime,
            uptime: () -> Long = SystemClock::uptimeMillis,
            wall: () -> Long = System::currentTimeMillis,
        ): WorkerGapLog = WorkerGapLog(worker, {}, sink, freeze, elapsed, uptime, wall)

        const val GAP_MS = 60_000L
        const val FREEZE_GAP_MS = 120_000L
        const val MAX_LINES = 5
        const val FREEZE_TTL_MS = 30L * 24 * 60 * 60_000L
        private const val CLOCK_SLACK_MS = 24L * 60 * 60_000L
        private const val AWAKE = "awake"
        private const val PREFS = "worker_gap"
        private const val KEY_PREFIX = "freeze_seen_"

        /** Device run 7 (G16 §8) decides this: if the OnePlus still freezes the worker in the foreground, the step goes. */
        const val FOREGROUND_STEP_ON = true

        /** `awake`, `asleep` or `mixed` for a gap of [gapMs] during which the phone was awake for [awakeMs]. */
        fun classOf(gapMs: Long, awakeMs: Long): String = when {
            awakeMs * 10 >= gapMs * 8 -> AWAKE
            awakeMs * 10 < gapMs * 2 -> "asleep"
            else -> "mixed"
        }

        /** Whether a freeze seen at [seenAt] still counts at [now] (wall clock, so a clock change is bounded: see the body). */
        fun freezeRecent(seenAt: Long?, now: Long): Boolean {
            if (seenAt == null) return false
            val age = now - seenAt
            // A stamp up to a day ahead is a small clock step back; one further ahead (a clock moved far back) is not trusted.
            return age in -CLOCK_SLACK_MS until FREEZE_TTL_MS
        }

        /** Whether [worker] should run as foreground work now: a freeze was measured within the TTL, and the step is on. */
        fun foregroundDue(store: FreezeStore, worker: String, now: Long): Boolean =
            FOREGROUND_STEP_ON && freezeRecent(runCatching { store.seenAt(worker) }.getOrNull(), now)
    }
}

/** A [DriveCopier] whose every call is timed into [gap]'s `in_call_ms`. Results, timeouts and exceptions pass through unchanged. */
internal class TimedCopier(private val inner: DriveCopier, private val gap: WorkerGapLog) : DriveCopier {
    override val where: String get() = inner.where
    override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome = gap.timed { inner.call(what, data, timeoutMs) }
    override fun close() = inner.close()
}
