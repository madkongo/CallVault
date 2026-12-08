/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V
import java.util.concurrent.CopyOnWriteArrayList

/** How an app call keeps both sides (BabApps #522, design §4), with the reason. Printed once per call: `app-call mic path: A11Y (LIST_CONFIRMED)`. */
internal data class MicPath(val path: A11yWord, val reason: A11yWord) {
    fun line(): SafeLine = SafeLine.of(V.RT_A11Y_PATH, Arg.code(path), Arg.code(reason))

    companion object {
        /** ON read back: the list path. Anything else: the no-list path (the 2.5.2 gate), with the failure as the reason. */
        fun of(o: A11yUidKeeper.Outcome): MicPath = when (o) {
            is A11yUidKeeper.Outcome.On -> MicPath(A11yWord.A11Y, A11yWord.LIST_CONFIRMED)
            is A11yUidKeeper.Outcome.Failed -> MicPath(A11yWord.NO_LIST, o.word)
        }

        /** The list was confirmed and our capture was still silenced, or silenced the call app: the phone does not honour it. */
        val QUIRK = MicPath(A11yWord.QUIRK, A11yWord.A11Y_NOT_HONOURED)
    }
}

/**
 * Whether the recorder's uid holds the two permissions that let a capture ride out Android's in-call silencing (BabApps #523, research note §1.3):
 * `CAPTURE_AUDIO_OUTPUT` and `BYPASS_CONCURRENT_RECORD_AUDIO_RESTRICTION`. a failed read says why (NO_BINDER, NO_METHOD, THREW), never DENIED.
 */
internal data class A11yPermissions(val captureOutput: PermAnswer, val concurrentBypass: PermAnswer) {
    companion object {
        val UNKNOWN = A11yPermissions(PermAnswer.THREW, PermAnswer.THREW)

        /** Read through the platform's package manager binder; one read per call, never throws. */
        fun read(uid: Int, reads: PackageReads = SystemPackageReads): A11yPermissions = A11yPermissions(
            reads.uidPermission("android.permission.CAPTURE_AUDIO_OUTPUT", uid),
            reads.uidPermission("android.permission.BYPASS_CONCURRENT_RECORD_AUDIO_RESTRICTION", uid),
        )
    }
}

/**
 * One app call's hold on the accessibility-uid list: sets it before the captures open, answers the near re-take's "is it ON", re-asserts on evidence,
 * and takes ours off at the call's end. Every step leaves an always-on line (capped) that rides on the capture health to the app's log.
 * Calls come from the capture start, the near feeder, the worker and the app's request; the keeper holds the one lock.
 */
internal class A11yHold(
    access: A11yUidAccess = A11yUidAccessReal,
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /** How long the capture start waits for the worker's first list answer before it goes on without the list (design B). */
    private val beginWaitMs: Long = BEGIN_WAIT_MS,
    /** Runs a job on the call's ONE list worker after [delayMs] (the default runs it at once, for tests). Every list read/write goes through it, never the feeder. */
    private val post: (Long, Runnable) -> Unit = { _, r -> r.run() },
    marker: A11yMarker = A11yMarker.NONE,
    /** The recorder's real uid (the daemon's `Process.myUid()`): the one the list entry is for. 0 is a root host, which does not use the list. */
    private val ownUid: Int = A11yUids.SHELL_UID,
    /** BabApps #523: what the recorder's uid may do, said once at the start; null (the default) says nothing. */
    private val shellPermissions: (() -> A11yPermissions)? = null,
) : A11yNear {
    private val lines = CopyOnWriteArrayList<String>()
    private val keeper = A11yUidKeeper(access, nowMs, ownUid, sink = ::record, marker = marker)

    @Volatile var path: MicPath = MicPath(A11yWord.NO_LIST, A11yWord.LIST_NOT_SET); private set
    @Volatile private var held = false
    /** Whether the call app's uid is known (the kit sets it from the session's cached value; the feeder only reads it). */
    @Volatile var uidKnownProvider: () -> Boolean = { true }
    private val uidUnknownNoted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** False says "the plain rule needs the call app's uid": said once per call, never guessed (the no-list gate then decides). */
    override val callUidKnown: Boolean
        get() = uidKnownProvider().also { known ->
            if (!known && uidUnknownNoted.compareAndSet(false, true)) record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.UID_UNKNOWN), Arg.uid(-1)))
        }

    /** Runs a list step; a throw is [fallback], and an interrupt is put back so the worker's owner still sees it. */
    private fun <T> guarded(fallback: T, step: () -> T): T = try { step() } catch (t: Throwable) {
        if (t is InterruptedException) Thread.currentThread().interrupt()
        fallback
    }

    @Volatile private var stopped = false
    @Volatile private var acting = false
    override val retakesStopped: Boolean get() = stopped || acting

    /** Whether a feeder waits instead of reading: the guard's act holds only the NEAR one (the far side keeps writing), a give-up holds both. */
    fun feederWaits(near: Boolean): Boolean = stopped || (near && acting)

    /** Set by the kit: the worker wrote the list because it had lost ours, so one re-take is wanted. */
    @Volatile var onListWritten: () -> Unit = {}

    /** The guard is releasing/re-opening our near right now: the feeder must not re-take or read it as a failure. */
    fun guardActing(on: Boolean) { acting = on }

    private val lastPostMs = java.util.concurrent.ConcurrentHashMap<A11yWord, Long>()

    /** Whether this call set the list and has not taken ours off yet. */
    val isActive: Boolean get() = held

    fun record(line: SafeLine) {
        val text = line.render()
        AppLogger.i(TAG, text)
        if (lines.size < MAX_LINES) lines += text
        else if (coreCapSaid.compareAndSet(false, true)) capped(A11yWord.CAP_HOLD)
    }

    private val diagLines = CopyOnWriteArrayList<String>()
    private val coreCapSaid = java.util.concurrent.atomic.AtomicBoolean(false)
    private val diagCapSaid = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * The BabApps #523 lines (route, other captures, permissions, track snapshots) have their own buffer, so they can never use the slots the hold's and the
     * guard's end-of-call evidence needs. Over [MAX_DIAG_LINES] a line is dropped and ONE "capped" line says so.
     */
    fun recordDiag(line: SafeLine) {
        val text = line.render()
        AppLogger.i(TAG, text)
        if (diagLines.size < MAX_DIAG_LINES) diagLines += text
        else if (diagCapSaid.compareAndSet(false, true)) capped(A11yWord.CAP_DIAG)
    }

    /** One line that says a cap was reached ([word] names which); it has its own slots after the cap, so the marker itself is never dropped. */
    fun capped(word: A11yWord) {
        val text = SafeLine.of(V.RT_A11Y_CAPPED, Arg.code(word)).render()
        AppLogger.i(TAG, text)
        diagLines += text
    }

    /**
     * Before the captures open: puts ours on the list and decides the path (design §3 step 1-3). One read, one write, one read-back, no retry; the work is
     * the worker's, and the start waits [beginWaitMs] at most: later than that the call goes on as NO_LIST (LIST_PENDING) and the path upgrades when the
     * worker confirms. Never throws.
     */
    fun begin() {
        if (ownUid == A11yUids.ROOT_UID) { // root mode is out of scope: the list is never touched, the no-list gate decides
            closed = true
            path = MicPath(A11yWord.NO_LIST, A11yWord.ROOT_HOST)
            record(SafeLine.of(V.RT_A11Y_ROOT)); record(path.line())
            return
        }
        held = true
        record(SafeLine.of(V.RT_A11Y_OWN, Arg.code(A11yWord.LIST_ENTRY), Arg.uid(ownUid)))
        val done = java.util.concurrent.CountDownLatch(1)
        post(0L, Runnable {
            val outcome = guarded(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_SETTER_THREW)) { keeper.assertList(A11yWord.SET, A11yWord.CALL_START, retry = false) }
            synchronized(this) { beginAnswered = true; path = MicPath.of(outcome); record(path.line()) }
            done.countDown()
            // After the answer the start waits for: a slow package manager delays only this worker, never the capture start (BabApps #523).
            shellPermissions?.let { probe ->
                val p = runCatching(probe).getOrDefault(A11yPermissions.UNKNOWN)
                recordDiag(SafeLine.of(V.RT_A11Y_PERMS, Arg.code(p.captureOutput), Arg.code(p.concurrentBypass)))
            }
        })
        val inTime = runCatching { done.await(beginWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!inTime) synchronized(this) {
            if (!beginAnswered) { path = MicPath(A11yWord.NO_LIST, A11yWord.LIST_PENDING); record(path.line()) }
        }
    }

    @Volatile private var beginAnswered = false

    /**
     * For the feeder: answers from the last confirmation only (a volatile read, no I/O). Evidence ([A11yWord.NEAR_SILENCED], [A11yWord.ZERO_RUN]) asks the
     * worker to put the list back (at most once per [capMs] per reason); a write that was needed asks for one re-take through [onListWritten].
     */
    override fun confirmOn(why: A11yWord): Boolean {
        if (why != A11yWord.BEFORE_RETAKE && !closed) requestReassert(why)
        return keeper.isConfirmedWithin(A11yUidKeeper.CONFIRM_WINDOW_MS)
    }

    private fun requestReassert(why: A11yWord) {
        val now = nowMs()
        val cap = if (why == A11yWord.ZERO_RUN) ZERO_RUN_CAP_MS else EVIDENCE_CAP_MS
        val last = lastPostMs[why]
        if (last != null && now - last < cap) return
        // ONE re-assert job at a time, queued or running: evidence repeats every second while a list read can take seconds (it never builds a queue).
        if (postReassert(why)) lastPostMs[why] = now
    }

    private fun postReassert(why: A11yWord): Boolean {
        if (!reassertPending.compareAndSet(false, true)) return false
        readPosted()
        post(0L, Runnable {
            try {
                if (closed) return@Runnable
                val o = reassert(why)
                if (o is A11yUidKeeper.Outcome.On && o.wrote) onListWritten()
            } finally { jobDone() }
        })
        return true
    }

    /** The one list job ended: a check that was asked while it ran (a call-app change) is posted now, never dropped. */
    private fun jobDone() {
        reassertPending.set(false)
        waitingCheck.getAndSet(null)?.let { if (!closed) postReassert(it) }
    }

    private val waitingCheck = java.util.concurrent.atomic.AtomicReference<A11yWord?>(null)

    /**
     * A re-assert check NOW for [why] (the call app's capture appeared or changed source): the confirmation is forgotten at once, so no re-take
     * runs on the old answer, and the worker puts the list back through [reassert] (no write when ours is still there). Never reads on the caller's thread.
     */
    fun requestCheck(why: A11yWord) {
        if (!held || closed || path.path == A11yWord.NO_LIST) return
        keeper.clearConfirmation()
        if (!postReassert(why)) {
            readPosted() // the check waits for the running job and reads right after it: that read answers the change event
            waitingCheck.set(why)
            if (!reassertPending.get()) waitingCheck.getAndSet(null)?.let { postReassert(it) } // the running job ended in between
        }
    }

    @Volatile private var lastPeriodicMs = NEVER_MS
    private val periodicRepairs = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var periodicUnreadableSaid = false

    /** Set by the guard when its own binder reading of the captures changed (BabApps #545 S1-H3); read by [periodicCheck], cleared when a read is posted. */
    @Volatile private var configChanged = false

    /**
     * The recording configuration changed (a capture appeared, ended, was silenced or un-silenced), seen by the guard's binder reading at no cost: the list
     * is read at the next [periodicCheck] turn, at most every [CHANGE_MIN_GAP_MS] (the old fixed rate). Android rewrites the list exactly when it
     * recalculates who is silenced, so this is where a dropped uid shows up first.
     */
    fun noteConfigChange() { configChanged = true }

    /**
     * Driven by the call being live (the guard's tick). The worker reads the list once, every [PERIODIC_MS] and, when the guard saw the capture
     * configuration change, as soon as [CHANGE_MIN_GAP_MS] have passed since the last read (BabApps #545 S1-H3: it was a full `dumpsys media.audio_policy`
     * every 3 s of every call). A read that another path just posted (a check, an observer change) counts as this turn's read: never two in one tick.
     * Nothing is written or logged when ours is there. When it is gone (Android rewrote the list with no Settings change, so the app's observer never
     * fired) the confirmation is cleared and the normal settle/merge path puts it back, reason [A11yWord.PERIODIC_CHECK]. Only the list path is checked;
     * one list job at a time; no I/O on the caller's thread.
     */
    fun periodicCheck() {
        if (!held || closed || (path.path != A11yWord.A11Y && path.path != A11yWord.QUIRK)) return
        val now = nowMs()
        val last = lastPeriodicMs
        if (last != NEVER_MS) {
            val sinceLast = now - last
            val due = sinceLast >= PERIODIC_MS || (configChanged && sinceLast >= CHANGE_MIN_GAP_MS)
            if (!due) return
        }
        if (!reassertPending.compareAndSet(false, true)) return
        lastPeriodicMs = now
        configChanged = false
        post(0L, Runnable {
            try {
                if (closed) return@Runnable
                when (guarded<Boolean?>(null) { keeper.checkPresent() }) {
                    true -> periodicUnreadableSaid = false
                    null -> if (!periodicUnreadableSaid) { periodicUnreadableSaid = true; record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.FAILED_UNREADABLE), Arg.uid(-1))) }
                    false -> {
                        periodicUnreadableSaid = false
                        // The repair is NEVER capped (a list that keeps losing us would otherwise cut the call); only its log lines are.
                        val n = periodicRepairs.incrementAndGet()
                        if (n <= MAX_PERIODIC_REPAIRS) record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.UID_MISSING), Arg.uid(ownUid)))
                        else if (n == MAX_PERIODIC_REPAIRS + 1) record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.PERIODIC_CAPPED), Arg.uid(ownUid)))
                        startSettle(null, emptySet(), A11yWord.PERIODIC_CHECK)
                    }
                }
            } finally { jobDone() }
        })
    }

    /** A list read was just posted by another path: it is this turn's read, so the periodic clock restarts and a pending change event is answered by it. */
    private fun readPosted() { lastPeriodicMs = nowMs(); configChanged = false }

    private val reassertPending = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var closed = false

    /**
     * [reassert] on the list worker, waited for at most [limitMs]; null when it did not answer in time (a list job ahead of it holds the keeper's lock).
     * For the guard's act, which must not leave our near released for seconds.
     */
    fun reassertWithin(why: A11yWord, limitMs: Long): A11yUidKeeper.Outcome? {
        val answer = java.util.concurrent.CompletableFuture<A11yUidKeeper.Outcome>()
        post(0L, Runnable { answer.complete(reassert(why)) })
        return try { answer.get(limitMs, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            null
        }
    }

    /** Whether ON was confirmed within [ms] and no accessibility change cleared it since (a clear forgets the confirmation). */
    fun confirmedWithin(ms: Long): Boolean = keeper.isConfirmedWithin(ms)

    /** Puts the list back now (a trigger, not a read from the cache); true when ON is read back. When the path was NO_LIST and this worked, it is A11Y from here on. */
    fun reassert(why: A11yWord): A11yUidKeeper.Outcome {
        if (ownUid == A11yUids.ROOT_UID) return A11yUidKeeper.Outcome.Failed(A11yWord.ROOT_HOST)
        val o = guarded<A11yUidKeeper.Outcome>(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_SETTER_THREW)) { keeper.assertList(A11yWord.REASSERT, why) }
        if (o.isOn && path.path == A11yWord.NO_LIST && path.reason != A11yWord.LIST_NOT_SET) { path = MicPath.of(o); record(path.line()) }
        return o
    }

    /** The phone did not honour a confirmed list: the path becomes QUIRK (logged once more, as the change). */
    fun markQuirk() {
        if (path == MicPath.QUIRK) return
        path = MicPath.QUIRK
        record(path.line())
    }

    /** The guard gave up: no more re-takes this call. */
    fun stopRetakes() { stopped = true }

    /**
     * At the call's end, after the captures are released: closes the list (a re-assert after this is a logged no-op) and takes ours off only when THIS call
     * wrote it. Once.
     */
    fun end() {
        if (!held) return
        held = false
        closed = true
        guarded(A11yWord.FAILED_SETTER_THREW) { keeper.closeAndRemove(A11yWord.REMOVE, A11yWord.CALL_END) }
    }

    /**
     * The app saw an accessibility change, or tells the enabled set at the call's start ([app] = the uids of the enabled services as AudioService computes
     * them; null when the app could not say). "ON" is forgotten at once. Then the worker waits for the list to settle (two identical reads [SETTLE_GAP_MS]
     * apart, at most [SETTLE_MAX_MS]; AudioService rewrites it in two steps), writes settled read + [app] + ours minus the uids [app] no longer holds,
     * reads it back, and checks again [RECHECK_MS] later.
     */
    fun onAppChange(app: Set<Int>?) {
        if (!held || closed) return
        keeper.clearConfirmation()
        val removed = if (app != null) (lastApp ?: emptySet()) - app else emptySet()
        if (app != null) lastApp = app
        startSettle(app, removed, A11yWord.APP_OBSERVER)
    }

    private fun startSettle(app: Set<Int>?, removed: Set<Int>, why: A11yWord) {
        val mine = generation.incrementAndGet()
        readPosted()
        post(0L, Runnable { settle(mine, app, removed, null, 0L, why) })
    }

    /** One per observer change: an older settle chain stops at its next step, so two overlapping chains never write each other's stale sets. */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile private var lastApp: Set<Int>? = null

    private fun settle(mine: Int, app: Set<Int>?, removed: Set<Int>, previous: List<Int>?, spentMs: Long, why: A11yWord) {
        if (closed || mine != generation.get()) return
        val read = guarded<List<Int>?>(null) { keeper.snapshot() }
        if ((read == null || read != previous) && spentMs < SETTLE_MAX_MS) {
            post(SETTLE_GAP_MS, Runnable { settle(mine, app, removed, read, spentMs + SETTLE_GAP_MS, why) })
            return
        }
        if (mine != generation.get()) return // a newer change came while this chain read
        writeSettled(app, removed, why)
        post(RECHECK_MS, Runnable { if (!closed && mine == generation.get()) writeSettled(app, removed, why) })
    }

    private fun writeSettled(app: Set<Int>?, removed: Set<Int>, why: A11yWord) {
        val o = guarded<A11yUidKeeper.Outcome>(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_SETTER_THREW)) { keeper.assertReconciled(A11yWord.REASSERT, why, app, removed) }
        if (o is A11yUidKeeper.Outcome.On && o.wrote) onListWritten()
        if (o.isOn && path.path == A11yWord.NO_LIST && path.reason != A11yWord.LIST_NOT_SET) { path = MicPath.of(o); record(path.line()) }
    }

    /** The lines this call wrote, for the capture health; "" when the list was never touched. */
    fun diagnostics(): String = (lines + diagLines).joinToString("\n")

    companion object {
        private const val TAG = "CV:A11yHold"
        private const val MAX_LINES = 60

        /** Own cap of the #523 lines (apart from [MAX_LINES]); the capped markers come on top of it. */
        const val MAX_DIAG_LINES = 40
        const val BEGIN_WAIT_MS = 1_500L
        const val SETTLE_GAP_MS = 300L
        const val SETTLE_MAX_MS = 2_000L
        const val RECHECK_MS = 1_500L
        const val EVIDENCE_CAP_MS = 1_000L
        const val ZERO_RUN_CAP_MS = 2_000L

        /** How often the live call's list is read to see that our uid is still on it, and how many of its repairs one call logs (repairs themselves are never capped). */
        const val PERIODIC_MS = 15_000L

        /**
         * The old fixed period, now the fastest a capture-configuration CHANGE may bring a list read (so the worst case is the old cost and the old detection
         * time). Why 15 s for the quiet turn: the read is a full `dumpsys media.audio_policy` under AudioPolicyService's lock (about 20 ms on the OP9, seconds
         * on a big phone: GitHub #97); the list only changes when Android recalculates silencing, which the guard's binder reading sees as a configuration
         * change, and a drop with no visible change is still found within one turn, well inside a call.
         */
        const val CHANGE_MIN_GAP_MS = 3_000L
        const val MAX_PERIODIC_REPAIRS = 10
        private const val NEVER_MS = Long.MIN_VALUE

        @Volatile private var startupNote = ""

        /**
         * Daemon start: takes a stale uid 2000 left by a crashed daemon off the list, but ONLY when our own marker says a daemon of ours wrote it AND no
         * uid-2000 capture is live ([shellCaptureLive]: null = could not tell) AND the list is readable. Otherwise it logs and leaves the list alone.
         * Answers the word of what happened. Never throws.
         */
        fun cleanStale(
            access: A11yUidAccess = A11yUidAccessReal,
            marker: A11yMarker = A11yMarker.NONE,
            shellCaptureLive: () -> Boolean? = { null },
            nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
            ownUid: Int = A11yUids.SHELL_UID,
        ): A11yWord = try {
            var said = ""
            val k = A11yUidKeeper(access, nowMs, ownUid, sink = { line -> said = line.render(); AppLogger.i(TAG, said) }, marker = marker)
            val word = when {
                ownUid == A11yUids.ROOT_UID -> A11yWord.ROOT_HOST
                !marker.isSet() -> A11yWord.NO_MARKER
                shellCaptureLive() != false -> A11yWord.SHELL_CAPTURE_LIVE
                else -> k.remove(A11yWord.CLEAN_STALE, A11yWord.DAEMON_START)
            }
            if (word == A11yWord.SHELL_CAPTURE_LIVE) {
                said = SafeLine.of(V.RT_A11Y_GUARD, Arg.code(word), Arg.uid(ownUid)).render()
                AppLogger.i(TAG, said)
            }
            // Only a stale uid that was really there, or one left alone on purpose, is worth a line in the next call's health (decided on the word).
            if (word != A11yWord.NO_MARKER && word != A11yWord.NOT_PRESENT) startupNote = said
            word
        } catch (t: Throwable) {
            if (t is InterruptedException) Thread.currentThread().interrupt()
            A11yWord.FAILED_SETTER_THREW
        }

        /** The daemon-start line, once: the next call's health carries it. */
        fun takeStartupNote(): String = startupNote.also { startupNote = "" }
    }
}
