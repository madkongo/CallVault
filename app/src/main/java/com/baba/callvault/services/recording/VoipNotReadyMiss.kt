/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipMissPolicy.NotReadyVerdict
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.VoipLines
import java.io.File

/**
 * An app call whose start found the recorder not connected, from that start to the verdict at its end (review N18).
 *
 * Calls are keyed by the coordinator's call counter, so a record whose end never arrived can never decide a later call:
 * a new not-ready start replaces it, and a start of another call that returns early forgets it. [onNotReadyStart],
 * [forgetOtherCalls], [clear] and [takeAtEnd] are cheap and run under the coordinator's lock; [settle] does the binder
 * call, the folder listing and the library read, and runs off the caller's thread.
 */
class VoipNotReadyMiss {

    /** What the decision reads and does; the phone in the app, a fake in tests. */
    interface Env {
        fun now(): Long
        /** [CallEvidence.activeCaptureSources]: null when unreadable (BabApps #554 C1, sampled across the call). */
        fun captureSources(): List<Int>?
        /** The audio mode is IN_COMMUNICATION; null when unreadable. */
        fun inCommunication(): Boolean?
        /** When the call in progress began, as noted by the process that saw it begin (kept across a kill); null = unknown. */
        fun liveCallBeganAt(): Long?
        /** The recorder is recording a session this process does not own; null when it could not be asked. */
        fun recorderRecordingUnowned(): Boolean?
        /** The staging folder's files. */
        fun stagedFiles(): List<File>
        /** [com.baba.callvault.system.storage.LiveStagingFiles.isLive]. */
        fun isLiveStaging(file: File): Boolean
        /** The library's recordings as (name, start); null when the library could not be read. */
        fun catalogued(): List<Pair<String, Long?>>?
        /** The always-on log. */
        fun record(line: SafeLine)
        /** Tell the user the call was not recorded (SEEN evidence). */
        fun reportMiss()
        /** BabApps #554 C2: no claim, folded into the outage notice as "may have been missed" (UNREADABLE / INCOMPLETE). */
        fun reportPossible()
    }

    /** Why a not-ready start no longer stands (a closed set, #484 R2; [template] holds the words the line always had). */
    enum class ClearReason(val template: VoipLines) {
        MASTER_SWITCH_OFF(VoipLines.NR_CLEAR_MASTER_SWITCH_OFF),
        VOIP_SWITCHED_OFF(VoipLines.NR_CLEAR_VOIP_SWITCHED_OFF),
        RECORDER_CONNECTED(VoipLines.NR_CLEAR_RECORDER_CONNECTED),
        MISSING_FOLDER_REPORTED(VoipLines.NR_CLEAR_MISSING_FOLDER_REPORTED),
        FILE_NOT_CREATED_REPORTED(VoipLines.NR_CLEAR_FILE_NOT_CREATED_REPORTED),
        RECONNECT_START_RECORDED(VoipLines.NR_CLEAR_RECONNECT_START_RECORDED),
    }

    data class Pending(val call: Int, val atMillis: Long, val callBeganAt: Long?, val evidence: CallSamples)

    data class Ended(val pending: Pending, val endedAtMillis: Long)

    private var pending: Pending? = null

    companion object {
        /** BabApps #554 C1: set by the coordinator at a not-ready start; run by [VoipCallDetector]'s 5 s endprobe heartbeat. */
        @Volatile var heartbeat: (() -> Unit)? = null
    }

    /** A start of [call] found no recorder. The first such start of a call stands; any other call's record is replaced. */
    @Synchronized
    fun onNotReadyStart(call: Int, env: Env) {
        val current = pending
        if (current != null && current.call == call) return
        if (current != null) env.record(SafeLine.of(VoipLines.NR_DROP_EARLIER))
        val now = env.now()
        pending = Pending(call, now, env.liveCallBeganAt(), CallSamples().with(env.captureSources(), env.inCommunication(), now, now))
    }

    /** BabApps #554 C1: one evidence sample, from the endprobe heartbeat (every 5 s) while this call's record stands. */
    @Synchronized
    fun sample(env: Env) {
        val current = pending ?: return
        pending = current.copy(evidence = current.evidence.with(env.captureSources(), env.inCommunication(), env.now(), current.atMillis))
    }

    /** A start of [call] began: a record of any other call is stale (its end never came) and is dropped. */
    @Synchronized
    fun forgetOtherCalls(call: Int, env: Env) {
        val current = pending ?: return
        if (current.call == call) return
        pending = null
        env.record(SafeLine.of(VoipLines.NR_DROP_EARLIER))
    }

    /** This call's not-ready start no longer stands ([why]): it was recorded after all, or it is not a miss. */
    @Synchronized
    fun clear(why: ClearReason, env: Env) {
        if (pending == null) return
        pending = null
        env.record(SafeLine.of(VoipLines.NR_CLEARED, Arg.line(SafeLine.of(why.template))))
    }

    /** [call] ended: its record, to [settle], or null when it has none. */
    @Synchronized
    fun takeAtEnd(call: Int, env: Env): Ended? {
        val current = pending ?: return null
        pending = null
        if (current.call != call) {
            env.record(SafeLine.of(VoipLines.NR_DROP_EARLIER))
            return null
        }
        return Ended(current, env.now())
    }

    /** The verdict, logged with what it rests on (which file or library entry matched); reports a real miss. */
    fun settle(ended: Ended, env: Env): NotReadyVerdict {
        val p = ended.pending
        val until = ended.endedAtMillis
        val unowned = env.recorderRecordingUnowned()
        val staged = if (unowned == true) null else VoipMissPolicy.stagedRecordingOfCall(env.stagedFiles(), p.atMillis, until, env::isLiveStaging)
        // The killed process's recording began with the call, before this process's start; never after the call ended.
        val from = minOf(p.callBeganAt ?: p.atMillis, p.atMillis) - OrphanSessionPolicy.SAME_CALL_MARGIN_MS
        val library = if (unowned == true || staged != null) null else env.catalogued()
        val catalogued = library?.let { VoipMissPolicy.cataloguedOfCall(it, from, until) }
        val found: Boolean? = when {
            staged != null || catalogued != null -> true
            unowned == true -> false
            library == null -> null
            else -> false
        }
        val evidence = p.evidence.summary(until)
        val verdict = VoipMissPolicy.notReadyAtCallEnd(evidence, unowned, found)
        env.record(
            SafeLine.of(
                com.baba.callvault.utils.safelog.templates.TrustLines.VOIP_NR_EVIDENCE, Arg.code(evidence), Arg.count(p.evidence.taken),
                Arg.count(p.evidence.bestRun), Arg.ms(p.evidence.maxGapMs),
            ),
        )
        val libraryArg: Arg = when {
            catalogued != null -> Arg.recording(catalogued)
            library == null && unowned != true && staged == null -> Arg.line(SafeLine.of(VoipLines.NR_WORD_UNREADABLE))
            else -> Arg.line(SafeLine.of(CallLines.WORD_NONE))
        }
        env.record(
            SafeLine.of(
                VoipLines.NR_SETTLE,
                unowned?.let { Arg.flag(it) } ?: Arg.line(SafeLine.of(CallLines.WORD_UNKNOWN)),
                staged?.let { Arg.recording(it.name) } ?: Arg.line(SafeLine.of(CallLines.WORD_NONE)),
                libraryArg,
                Arg.flag(evidence == AppCallMissWatch.Evidence.SEEN),
                p.callBeganAt?.let { Arg.epochMs(it) } ?: Arg.line(SafeLine.of(CallLines.WORD_UNKNOWN)),
                Arg.code(verdict),
            ),
        )
        if (verdict == NotReadyVerdict.REPORT) env.reportMiss()
        if (verdict == NotReadyVerdict.POSSIBLE) env.reportPossible()
        return verdict
    }
}
