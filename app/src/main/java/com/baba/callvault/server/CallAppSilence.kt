/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap

/**
 * Whether the call app's own capture is silenced, asked of the audio service's recording configurations first (a binder read, no fork) and of a full
 * `dumpsys audio` only when the binder cannot say (BabApps #545 S1-M4). The recorder (shell uid) sees every client's configuration unanonymised, and each
 * carries `isClientSilenced` and `isClientActive` (API 29+), the same two facts the dump's `rec start ... silenced` lines print.
 *
 * The dump stays the source for what only it holds: the order of events (was the call app silenced AFTER our own capture start, with no other client
 * between) and the package name, which the evidence line needs. So a SILENCED answer still takes the dump; the usual answer after a re-take, "not silenced",
 * does not.
 */
internal object CallAppSilence {
    /** The call app's live captures by the binder's reading. */
    enum class Verdict { NO_CAPTURE, NOT_SILENCED, SILENCED }

    /** [uid]'s live captures (paused ones are not live, as a stopped one is not in the dump); null when the list is unread or a flag is not told. */
    fun verdictOf(caps: List<RawCap>?, uid: Int): Verdict? {
        if (caps == null || uid < 0) return null
        val live = caps.filter { it.uid == uid && it.active != false }
        if (live.isEmpty()) return Verdict.NO_CAPTURE // only a hint: an empty or short list (anonymised, filtered) is not proof of "none", so callers confirm with the dump
        if (live.any { it.silenced == true }) return Verdict.SILENCED
        return if (live.all { it.silenced == false }) Verdict.NOT_SILENCED else null
    }

    /**
     * For the stale-mute probe: true when the call app has a live capture that is not silenced, false when it is silenced (or the dump shows none), null when neither the
     * binder nor the dump could say (as before: no uid, or no dump).
     */
    fun liveNotSilenced(uid: Int, liveCaps: () -> List<RawCap>?, dump: () -> String?): Boolean? {
        if (uid == VoipAppIdentity.UID_UNKNOWN) return null
        when (verdictOf(runCatching(liveCaps).getOrNull(), uid)) {
            Verdict.NOT_SILENCED -> return true
            Verdict.SILENCED -> return false
            Verdict.NO_CAPTURE, null -> Unit // an empty list is not proof of "no capture": the dump confirms
        }
        return dump()?.let { d -> MicYield.callAppState(d, uid)?.let { !it.silenced } ?: false }
    }

    /**
     * What the contention check after a re-take learned. [settledBy] is NOT_SILENCED when the binder settled it with no dump (a list with no capture of the call app is never settled: the dump confirms it) (so there is no
     * evidence to write); otherwise the dump was the source ([dumpRead] says whether it was read, [state] what it showed): the binder could not say, or the
     * call app IS silenced and the evidence needs the dump's event order and package.
     */
    data class Look(val settledBy: Verdict?, val dumpRead: Boolean, val state: MicYield.ClientState?, val source: Int? = null)

    /** The audio source of the call app's live capture, from the binder (the move to MIC is the #522 signal the old debug line carried). */
    private fun binderSource(caps: List<RawCap>?, uid: Int): Int? = caps?.firstOrNull { it.uid == uid && it.active != false }?.source

    fun look(uid: Int, ourSession: Int, liveCaps: () -> List<RawCap>?, dump: () -> String?): Look {
        if (uid == VoipAppIdentity.UID_UNKNOWN) return Look(null, false, null)
        val caps = runCatching(liveCaps).getOrNull()
        val verdict = verdictOf(caps, uid)
        if (verdict == Verdict.NOT_SILENCED) return Look(verdict, false, null, binderSource(caps, uid))
        val text = dump()
        return Look(null, text != null, text?.let { MicYield.callAppState(it, uid, ourSession) })
    }
}
