/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V
import java.util.concurrent.atomic.AtomicLong

/**
 * One app call's guard and list hold, wired together (BabApps #522): the [NearGuard] reads the call app's captures and acts, through the session's own
 * release, re-open and give-up; the [A11yHold] keeps the list. Also carries the one pending "re-take now" the list change asks for.
 */
internal class NearGuardKit(
    val hold: A11yHold,
    readCaps: () -> List<VoipCallCandidates.RawCap>?,
    callUid: () -> Int,
    userMuted: () -> Boolean?,
    private val releaseNear: () -> Unit,
    private val reopenNear: () -> Boolean,
    private val giveUpNear: (Int) -> Unit,
    private val elapsedMs: () -> Long = { 0L },
    uidKnown: () -> Boolean = { true },
    /** False while the capture is suspended (a carrier call), stopping or yielded: the call app's silence then is not ours to act on. */
    private val mayHold: () -> Boolean = { true },
    /** Whether our near capture exists: with none (suspended, released) there is nothing to give up or re-open. */
    private val hasNear: () -> Boolean = { true },
    /** BabApps #523: one bounded look at AudioFlinger's tracks at a moment ([A11yWord.FIRST_MUTE]); must not block the worker. */
    private val tracksSnapshot: (A11yWord) -> Unit = {},
    /** BabApps #523: the call app's captures with their routed device, for one uid (bounded); only the guard asks. */
    callAppDevice: (Int) -> List<VoipCallCandidates.RawCap>? = { null },
) : NearGuard.Actions {
    override fun trackSnapshot(moment: A11yWord) = tracksSnapshot(moment)

    val guard = CallAppGuard()
    val near = NearGuard(guard, readCaps, callUid, userMuted, this, diag = hold::recordDiag, capped = hold::capped, callAppDevice = callAppDevice, log = hold::record, capsWhy = VoipCallCandidatesReads::lastLiveFailure, capsReadStart = VoipCallCandidatesReads::clearLiveFailure)
    private val retakeWantedAtMs = AtomicLong(NO_REQUEST)

    init {
        // The worker put our uid back because it was gone: a start makes Android recalculate who is silenced, so one re-take now, and a reading soon.
        hold.onListWritten = { retakeWantedAtMs.set(elapsedMs()); near.soon(elapsedMs()) }
        hold.uidKnownProvider = uidKnown
        VoipCallCandidatesReads.endCall() // a new call: the last call's mode owner answers for nothing
    }

    /** One guard reading, on the worker. The feeder is told (through the hold) that the guard is acting, so it neither re-takes nor reads the released record as a failure. */
    fun tickOnWorker(nowMs: Long, nearRoute: () -> NearGuard.NearRoute? = { null }, nearSilenced: () -> Boolean?): Boolean {
        // The guard reading first: a change it sees (callAppChanged, configChanged) is answered by ONE list read, and the periodic turn that follows in the same tick sees it was posted (BabApps #545 S1-H3).
        try {
            if (!mayHold() || !hasNear()) return false // suspended or ended: the capture is not ours to guard now, and a give-up here would end a call that resumes
            return try { near.tick(nowMs, nearRoute, nearSilenced) } finally { hold.guardActing(false) }
        } finally {
            if (mayHold()) { hold.watchTick(); hold.periodicCheck() } // the call being live drives them, guard evidence or not; the watch is one in-process binder read, the check only posts to the list worker
        }
    }

    /**
     * Whether a list change asked for a re-take and it is still wanted. The request STAYS until [clearRetakeRequest] (a re-take that was blocked or paused
     * is tried again, never dropped silently) and expires after [REQUEST_TTL_MS], said in the log.
     */
    fun peekRetakeRequest(nowMs: Long): Boolean {
        val at = retakeWantedAtMs.get()
        if (at == NO_REQUEST) return false
        if (nowMs - at <= REQUEST_TTL_MS) return true
        if (retakeWantedAtMs.compareAndSet(at, NO_REQUEST)) hold.record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.RETAKE_EXPIRED), Arg.uid(-1)))
        return false
    }

    /** The call's guard is done: its final unread count is said, then the list hold ends. */
    fun end() { runCatching { near.finish() }; hold.end(); VoipCallCandidatesReads.endCall() }

    fun clearRetakeRequest() { retakeWantedAtMs.set(NO_REQUEST) }

    /** Why the guard gave up, for the evidence the app reads: the real cause, never a generic word. */
    @Volatile var giveUpCause: A11yWord = A11yWord.GUARD_GAVE_UP; private set

    override fun releaseNear() { hold.guardActing(true); releaseNear.invoke() }

    /**
     * The act's re-assert waits [REASSERT_LIMIT_MS] at most. On a timeout a confirmation younger than [FRESH_MS] (and not cleared since) is trusted and the
     * re-open goes ahead (the guard re-checks [NearGuard.SOON_MS] later as usual); otherwise the act fails as REASSERT_FAILED. The timeout is logged.
     */
    override fun reassert(): Boolean {
        val outcome = hold.reassertWithin(A11yWord.CALL_APP_SILENCED, REASSERT_LIMIT_MS)
        if (outcome != null) return outcome.isOn
        hold.record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.REASSERT_TIMEOUT), Arg.uid(-1)))
        return hold.confirmedWithin(FRESH_MS)
    }

    override fun callAppChanged() = hold.requestCheck(A11yWord.CALL_APP_CHANGED)

    override fun configChanged() = hold.noteConfigChange()

    override fun reopen(): Boolean = reopenNear()

    override fun mayAct(): Boolean = mayHold()

    @Volatile private var failedStep: A11yWord? = null
    override fun noteFailure(word: A11yWord) { failedStep = word }

    /** The other captures as the guard last read them (no read of the feeder's own): Unread when the reading is missing or old. */
    fun cachedOthers(nowMs: Long, ownUid: Int, target: Int?): OtherCaptures.Reading = OtherCaptures.read(near.cachedCaps(nowMs), ownUid, target)

    override fun giveUp(uid: Int) {
        if (!mayHold()) return // a stop or a carrier-call suspension got in during the act: that is not the phone ignoring the list
        hold.stopRetakes()
        val step = failedStep // a failed step (re-assert, re-open) is named as that; only a confirmed list the call app was still silenced under is a QUIRK
        if (step == null && hold.path.path == A11yWord.A11Y) hold.markQuirk()
        giveUpCause = step ?: hold.path.path.takeIf { it == A11yWord.QUIRK || it == A11yWord.NO_LIST } ?: A11yWord.GUARD_GAVE_UP
        hold.record(SafeLine.of(V.RT_A11Y_GUARD, Arg.code(A11yWord.GUARD_GAVE_UP), Arg.uid(uid)))
        giveUpNear(uid)
    }

    companion object {
        private const val NO_REQUEST = Long.MIN_VALUE

        /** How long the act waits for its re-assert, and how old a confirmation may be to be trusted when it did not answer. */
        const val REASSERT_LIMIT_MS = 1_500L
        const val FRESH_MS = 5_000L

        /** A wanted re-take that has not happened this long after the list change is not wanted any more. */
        const val REQUEST_TTL_MS = 10_000L
    }
}
