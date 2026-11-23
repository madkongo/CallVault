/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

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
    private val log: (String) -> Unit,
    private val warn: (String) -> Unit,
    /** Starts a fresh record; returns the failure, or null when it started. */
    private val start: (T) -> Throwable? = { null },
) {
    enum class Kind { IDLE, OPEN_FAILED, RETOOK, REJECTED }

    class Result<T>(val kind: Kind, val fresh: T? = null, val platformSilenced: Boolean? = null)

    /** The always-on line for a quiet mic after the call audio ended; "" until it happened. */
    @Volatile var endNote = ""

    fun onChunk(
        current: T, allZero: Boolean, paused: Boolean, nowMs: Long,
        isSilenced: (T) -> Boolean?, openFresh: (T) -> T?, swapAudit: () -> Unit,
    ): Result<T> {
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
        if (!quiet.onChunk(allZero, paused, muted, blocked) { silencedNow() == true }) return Result(Kind.IDLE)
        val platformSilenced = silencedNow()
        val fresh = openFresh(current) ?: return Result(Kind.OPEN_FAILED)
        val startFailure = start(fresh)
        if (startFailure != null) {
            // An unstarted record swapped in would fail its first read and end the near side for the rest of the call.
            runCatching { release(fresh) }
            warn("VoIP re-take: the fresh mic record failed to start (${startFailure.message}); keeping the current record, will try again")
            return Result(Kind.OPEN_FAILED)
        }
        val swap = slot.swap(fresh, mayHold, swapAudit)
        swap.hookError?.let { warn("VoIP re-take: audit bookkeeping failed (${it.message}); the swap itself went through") }
        if (!swap.accepted) return Result(Kind.REJECTED)
        swap.previous?.let(release)
        return Result(Kind.RETOOK, fresh, platformSilenced)
    }

    private fun noteEnded() {
        if (endNote.isNotEmpty()) return
        endNote = "VoIP near mic quiet after the call audio ended (mode left call mode at ${mode.leftAtMs}ms): no re-take"
        log(endNote)
    }

    /** The mute state now; logs each change as it happens (the always-on copy rides on the capture diagnostics). */
    private fun sampleMute(nowMs: Long): Boolean {
        val spellsBefore = mute.spells
        val wasMuted = mute.muted
        val wasReadable = mute.readable
        val muted = mute.sample(nowMs)
        if (muted && !wasMuted && mute.spells > spellsBefore) log("VoIP mic muted by the call app at ${nowMs}ms")
        if (!muted && wasMuted) log("VoIP mic unmuted at ${nowMs}ms (spell ${mute.spells}, ${mute.totalMutedMs}ms muted so far, ${quiet.avoided} re-takes avoided)")
        if (wasReadable && !mute.readable) warn("VoIP mic mute state unreadable; re-takes behave as before")
        return muted
    }
}
