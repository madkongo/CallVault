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
) {
    companion object {
        /** Stale-mute re-takes allowed per call (#412 G3): a mute that really is applied would only churn the mic, and whose it is cannot be told. */
        const val MAX_STALE_RESCUES = 1
    }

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
    ): Result<T> {
        if (!allZero) skipRunOpen = false
        val muted = if (allZero || mute.muted) sampleMute(nowMs) else false
        if (allZero) mode.sample(nowMs)
        val ended = mode.blocks(nowMs)
        val blocked = !mayHold() || ended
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
        if (!quiet.onChunk(
                allZero, paused, muted, blocked,
                silencedWhileMuted = { silencedNow() == true || staleMuteRescue(callAppLive, ::retakeAllowed) },
                silencedOnRun = { silencedNow() },
            )) return Result(Kind.IDLE)
        val platformSilenced = silencedNow()
        // §5.3: never take the mic back while another app may be capturing it (or while that cannot be told): a re-take can silence
        // the call app's own capture, which mutes the user. The near side is then lost and reported, never rescued by muting.
        val others = othersNow()
        when (OtherCaptures.decide(others, platformSilenced)) {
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
