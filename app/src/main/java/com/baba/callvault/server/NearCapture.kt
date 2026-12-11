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
import com.baba.callvault.utils.safelog.templates.RecorderLines
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * The near feeder's decision and swap, split from the thread and the AudioRecord so it can be driven with fakes.
 *
 * Order, per chunk: ask the system about mute (only on a zero chunk or while a mute spell is open), sample the audio
 * mode on a zero chunk, work out whether a re-take is blocked (capture ending, or the call audio ended within the last
 * few seconds), then the quiet streak. When it fires: open a fresh record, swap it into the [slot] under the slot's
 * lock (the audit ids move in the same critical section), and only then release the record it replaced. A stop or
 * suspend that got in first leaves the slot rejecting the fresh record, which it releases itself (review C120).
 */
internal class NearCapture<T : Any>(
    val slot: RecordSlot<T>,
    private val quiet: QuietMicStreak,
    private val mute: MicMuteWatch,
    private val mode: CallModeWatch,
    private val mayHold: () -> Boolean,
    private val release: (T) -> Unit,
    private val log: (SafeLine) -> Unit,
    private val warn: (SafeLine) -> Unit,
    /** Starts a fresh record; returns the failure, or null when it started. */
    private val start: (T) -> Throwable? = { null },
    /**
     * G03 §5.3 (#390): whether another app captures right now, read when a full quiet streak asks for a re-take. No default on
     * purpose: a caller that forgets it would re-take blind and could mute the user to the far side.
     */
    private val otherCaptures: () -> OtherCaptures.Reading,
    /** #522: the accessibility-uid list state; [A11yNear.OFF] (no list: today's gate) unless the recorder wired one. */
    private val a11y: A11yNear = A11yNear.OFF,
    /**
     * #522: the other captures as the worker last read them, for a pending forced re-take, which asks every chunk (20 ms): the feeder never forks a read for it.
     * Null: no cache, the forced path reads through [otherCaptures] like any other.
     */
    private val cachedOthers: (() -> OtherCaptures.Reading)? = null,
) {
    companion object {
        /** Stale-mute re-takes allowed per call (#412 G3): a mute that really is applied would only churn the mic, and whose it is cannot be told. */
        const val MAX_STALE_RESCUES = 1

        /** #522: this long of continuous EXACT-zero near samples while not muted is evidence the mic was taken, also where Android does not say silenced. */
        const val EXACT_ZERO_EVIDENCE_MS = 2_000L
        private const val NO_RUN = Long.MIN_VALUE
    }

    /** Where the current run of exact-zero chunks, not muted, began (ms since the capture started). */
    private var exactZeroSinceMs = NO_RUN

    enum class Kind { IDLE, OPEN_FAILED, RETOOK, REJECTED }

    class Result<T>(val kind: Kind, val fresh: T? = null, val platformSilenced: Boolean? = null)

    /** The always-on line for a quiet mic after the call audio ended; "" until it happened. */
    @Volatile var endNote = ""

    /** Zero runs whose re-take was not made because another app captured or the other captures were unreadable (§5.3). */
    @Volatile var retakeSkipRuns = 0; private set
    @Volatile private var skipRunsLive = 0
    @Volatile private var skipRunsUnread = 0
    @Volatile private var lastOther: OtherCaptures.Reading.Live? = null
    private var skipRunOpen = false

    /**
     * The always-on summary of the re-takes that were not made so the call app keeps its mic (§5.3): "" until one was. The app
     * copies it to its own always-on log, so field logs measure how often the call app wins the mic.
     */
    fun retakeSkipNote(): String {
        if (retakeSkipRuns == 0) return ""
        return SafeLine.of(RecorderLines.RS_NC_RETAKES_SKIPPED, Arg.count(retakeSkipRuns), Arg.count(skipRunsLive), Arg.count(skipRunsUnread), lastOtherArg(lastOther)).render()
    }

    private fun lastOtherArg(last: OtherCaptures.Reading.Live?): Arg = Arg.line(if (last == null) SafeLine.of(RecorderLines.RS_NC_LAST_NONE) else SafeLine.of(RecorderLines.RS_NC_LAST_OTHER, Arg.uid(last.uid), Arg.status(last.source)))

    fun onChunk(
        current: T, allZero: Boolean, paused: Boolean, nowMs: Long,
        isSilenced: (T) -> Boolean?, openFresh: (T) -> T?, swapAudit: () -> Unit,
        callAppLive: () -> Boolean? = { null },
        /** #522: a re-take now, without waiting for the quiet streak (the list was just put back and a start makes Android recalculate). */
        forceRetake: Boolean = false,
    ): Result<T> {
        if (!allZero) skipRunOpen = false
        val muted = if (allZero || mute.muted) sampleMute(nowMs) else false
        if (!allZero || muted) exactZeroSinceMs = NO_RUN else if (exactZeroSinceMs == NO_RUN) exactZeroSinceMs = nowMs
        if (allZero) mode.sample(nowMs)
        val ended = mode.blocks(nowMs)
        val blocked = !mayHold() || ended || a11y.retakesStopped
        if (blocked && allZero && ended) noteEnded()
        var silenced: Boolean? = null
        var silencedRead = false
        fun silencedNow(): Boolean? {
            if (!silencedRead) { silenced = runCatching { isSilenced(current) }.getOrNull(); silencedRead = true }
            return silenced
        }
        // The gate's reading is taken once per chunk and shared: the stale-mute rescue asks it BEFORE it claims a re-take or spends
        // its budget (a re-take the gate would refuse is never claimed), and the gate below uses the same answer.
        var othersRead: OtherCaptures.Reading? = null
        fun othersNow(): OtherCaptures.Reading =
            othersRead ?: runCatching(otherCaptures).getOrDefault(OtherCaptures.Reading.Unread).also { othersRead = it }
        fun retakeAllowed(): Boolean = OtherCaptures.decide(othersNow(), silencedNow()) == OtherCaptures.Retake.RETAKE
        // #522: with the list confirmed ON the call app and our near never silence each other, so the 2.5.1 rule is back: re-take after a full
        // streak of zeros, muted or not, while the call app captures. Only when the other captures could be READ (the guard's check after the
        // re-take reads the same list; a re-take that cannot be checked is never made). Asked once per chunk, and only when a streak asks.
        var simple: Boolean? = null
        fun simpleRule(): Boolean = simple ?: (a11y.callUidKnown && othersNow() !is OtherCaptures.Reading.Unread && a11y.confirmOn(evidenceWord(nowMs, ::silencedNow))).also { simple = it }
        // A pending forced re-take is tried every chunk, so it asks only cheap things (the worker's cached reading and the 2 s confirmation). When it cannot
        // go ahead it falls through to the normal path: a re-take that waits must never turn off the quiet streak's own rule.
        fun forcedNow(): Boolean {
            if (!forceRetake || blocked || paused) return false
            val read = cachedOthers?.let { runCatching(it).getOrDefault(OtherCaptures.Reading.Unread) } ?: othersNow()
            return (a11y.callUidKnown && read !is OtherCaptures.Reading.Unread && a11y.confirmOn(A11yWord.BEFORE_RETAKE)).also { if (it) simple = true }
        }
        val fire = forcedNow() || quiet.onChunk(
            allZero, paused, muted, blocked,
            silencedWhileMuted = { simpleRule() || silencedNow() == true || staleMuteRescue(callAppLive, ::retakeAllowed) },
            silencedOnRun = { if (simpleRule()) true else silencedNow() },
        )
        if (!fire) return Result(Kind.IDLE)
        val platformSilenced = silencedNow()
        // §5.3: never take the mic back while another app may be capturing it (or while that cannot be told): a re-take can silence
        // the call app's own capture, which mutes the user. The near side is then lost and reported, never rescued by muting.
        val others = othersNow()
        when (if (simple == true) OtherCaptures.Retake.RETAKE else OtherCaptures.decide(others, platformSilenced)) {
            OtherCaptures.Retake.RETAKE -> Unit
            OtherCaptures.Retake.PAUSE -> return Result(Kind.IDLE)
            OtherCaptures.Retake.OTHER_LIVE, OtherCaptures.Retake.OTHER_UNREAD -> {
                noteRetakeSkipped(others)
                return Result(Kind.IDLE)
            }
        }
        val fresh = openFresh(current) ?: return Result(Kind.OPEN_FAILED)
        val startFailure = start(fresh)
        if (startFailure != null) {
            // An unstarted record swapped in would fail its first read and end the near side for the rest of the call.
            runCatching { release(fresh) }
            warn(SafeLine.of(RecorderLines.RS_NC_RETAKE_FAILED, Arg.failure(startFailure)))
            return Result(Kind.OPEN_FAILED)
        }
        val swap = slot.swap(fresh, mayHold, swapAudit)
        swap.hookError?.let { warn(SafeLine.of(RecorderLines.RS_NC_AUDIT_FAILED, Arg.failure(it))) }
        if (!swap.accepted) return Result(Kind.REJECTED)
        swap.previous?.let(release)
        return Result(Kind.RETOOK, fresh, platformSilenced)
    }

    /** Why the list is asked about now: Android says our near is silenced, or 2 s of exact zeros while not muted, else the routine check before a re-take. */
    private fun evidenceWord(nowMs: Long, silenced: () -> Boolean?): A11yWord = when {
        silenced() == true -> A11yWord.NEAR_SILENCED
        exactZeroSinceMs != NO_RUN && nowMs - exactZeroSinceMs >= EXACT_ZERO_EVIDENCE_MS -> A11yWord.ZERO_RUN
        else -> A11yWord.BEFORE_RETAKE
    }

    /** One count and one line per zero run, not per streak: a long quiet run asks again every streak and says nothing new. */
    private fun noteRetakeSkipped(others: OtherCaptures.Reading) {
        (others as? OtherCaptures.Reading.Live)?.let { lastOther = it }
        if (skipRunOpen) return
        skipRunOpen = true
        retakeSkipRuns++
        if (others is OtherCaptures.Reading.Live) {
            skipRunsLive++
            log(SafeLine.of(RecorderLines.RS_NC_SKIPPED_LIVE, Arg.uid(others.uid), Arg.status(others.source)))
        } else {
            skipRunsUnread++
            log(SafeLine.of(RecorderLines.RS_NC_SKIPPED_UNREAD))
        }
    }

    private var staleRescues = 0

    /**
     * A full streak of zeros under a mute (audit #3). A mute that was already on when the capture began and never
     * changed in this call is not one the user pressed; if the CALL APP's own capture is live (not silenced) while we
     * read zeros, it is we who are dead, so re-take. A mute flipped during the call is the user's and is never asked
     * about (no change for a normal mute). The call app not capturing, or unknown, leaves it alone. Every verdict is
     * written to the always-on diagnostics; bounded to [MAX_STALE_RESCUES] re-takes per call.
     *
     * #412 G3: "the call app's capture is live and not silenced" is true under a REAL global mute too, so it is not proof the mute is
     * stale. The re-take happens only when the system's mute flag reads NOT muted at this very moment (a flag that is still set, or
     * cannot be read, is a mute we cannot tell the owner of: no re-take, and the line says so).
     */
    private fun staleMuteRescue(callAppLive: () -> Boolean?, retakeAllowed: () -> Boolean): Boolean {
        if (!mute.spellAtCaptureStart) {
            noteMidCallMute(callAppLive)
            return false
        }
        if (staleRescues >= MAX_STALE_RESCUES) {
            mute.noteStaleVerdict("VoIP stale mute: $MAX_STALE_RESCUES re-takes already made and the mic is still zero; no more re-takes under this mute")
            return false
        }
        // The gate (§5.3) decides first: a re-take it would refuse is neither claimed in the log nor counted against the budget.
        if (!retakeAllowed()) {
            mute.noteStaleVerdict(V.RT_MUTE_STALE_NO_RETAKE.text)
            return false
        }
        val live = liveForSpell(callAppLive)
        return when (live) {
            true -> if (mute.readNow() != false) {
                mute.noteStaleVerdict(V.RT_MUTE_STALE_UNTOLD.text)
                false
            } else {
                staleRescues++
                mute.noteStaleVerdict("VoIP stale mute verdict: the mute was already on at capture start and the call app's own capture is live and not silenced while ours reads zeros; the mute is not the user's, re-taking")
                true
            }
            false -> {
                mute.noteStaleVerdict("VoIP stale mute verdict: the call app is not capturing either; treated as the user's mute, no re-take")
                false
            }
            null -> {
                mute.noteStaleVerdict("VoIP stale mute verdict: the call app's capture state is not known yet or cannot be read; no re-take this time")
                false
            }
        }
    }

    private var midCallNotedSpell = -1
    private var cachedSpell = -1
    private var cachedLive: Boolean? = null

    /** The call app's state, asked once per mute spell once there is a definite answer (every read forks dumpsys). */
    private fun liveForSpell(callAppLive: () -> Boolean?): Boolean? {
        val spell = mute.spells
        if (cachedSpell == spell) cachedLive?.let { return it }
        val asked = runCatching(callAppLive).getOrNull()
        if (asked != null) { cachedSpell = spell; cachedLive = asked }
        return asked
    }

    /**
     * A mute that began during the call cannot be told from the user's own (dumpsys does not say who set it), so it is
     * never re-taken. The case that could be a stale one, our zeros while the call app's capture is live, is written
     * to the always-on diagnostics once per call so a field report shows it.
     */
    private fun noteMidCallMute(callAppLive: () -> Boolean?) {
        if (midCallNotedSpell == mute.spells) return
        val live = liveForSpell(callAppLive) ?: return
        midCallNotedSpell = mute.spells
        mute.noteStaleVerdict(
            if (live) "VoIP mute began during the call and our mic reads zeros while the call app capturing is live and not silenced: " +
                "could be a stale mute from another app, treated as the user's mute, no re-take"
            else "VoIP mute began during the call and the call app is not capturing either: the user's mute, no re-take",
        )
    }

    private fun noteEnded() {
        if (endNote.isNotEmpty()) return
        val line = SafeLine.of(RecorderLines.RS_NC_QUIET_ENDED, Arg.ms(mode.leftAtMs))
        endNote = line.render()
        log(line)
    }

    /** The mute state now; logs each change as it happens (the always-on copy rides on the capture diagnostics). */
    private fun sampleMute(nowMs: Long): Boolean {
        val spellsBefore = mute.spells
        val wasMuted = mute.muted
        val wasReadable = mute.readable
        val muted = mute.sample(nowMs)
        if (muted && !wasMuted && mute.spells > spellsBefore) log(SafeLine.of(RecorderLines.RS_NC_MUTED, Arg.ms(nowMs)))
        if (!muted && wasMuted) log(SafeLine.of(RecorderLines.RS_NC_UNMUTED, Arg.ms(nowMs), Arg.count(mute.spells), Arg.ms(mute.totalMutedMs), Arg.count(quiet.avoided)))
        if (wasReadable && !mute.readable) warn(SafeLine.of(RecorderLines.RS_NC_UNREADABLE))
        return muted
    }
}
