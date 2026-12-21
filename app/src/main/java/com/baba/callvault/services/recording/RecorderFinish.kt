/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureRecoveryLog
import com.baba.callvault.server.encoder.FinishLine
import com.baba.callvault.services.recording.verdict.FinishState

/**
 * What the app makes of the recorder's finish line (BabApps #432, §2c; brief correction 3). This replaces the old guess
 * (`stopped && !isRecording()`), which was true while the recorder's encoder was still writing the file.
 *
 * - No line (an older recorder, or an answer that did not come): UNKNOWN, never finished.
 * - FINALISED with mux=ok and eos=ok: FINALISED. Done without the tail or the trailer: UNFINALISED, nothing to wait for.
 * - UNFINALISED (the encoder is still at it) or FAILED (mux threw): the late path, off the main thread, waits and re-reads.
 * - After the wait, only a confirmed line of the SAME session is FINALISED; otherwise the file is probed, and a file that merely
 *   opens is still UNFINALISED (published, never Verified); one that does not open is FAILED_RAW_KEPT (kept, never deleted).
 *
 * Round 2 (B1-2): a line from an earlier capture is never read as this one's. The recorder says each capture's id when its start
 * is accepted ([startedId]); a line with another id is UNKNOWN. Without a known id (an older recorder), a line whose id is not newer
 * than the last one read from the same recorder is UNKNOWN; a new recorder binder resets that (its counter starts again at 1).
 */
object RecorderFinish {
    /**
     * [finalNow]: the line is final (FAILED): the late step probes at once, no polling. [neverStarted]: FAILED with nothing written
     * (the start failed on every path, round 3 B2-2): the ordinary empty-capture path, never "raw audio kept".
     */
    data class AtRelease(val state: FinishState, val waitLate: Boolean, val id: Long?, val finalNow: Boolean = false, val neverStarted: Boolean = false)

    /** The last id read per recorder binder, for captures whose own id is not known. */
    class IdMemo {
        private var binder: Any? = null
        private var last = 0L

        @Synchronized
        fun acceptNewer(id: Long, from: Any?): Boolean {
            if (from == null || from !== binder) { binder = from; last = 0L }
            if (id <= last) return false
            last = id
            return true
        }
    }

    /** One per app process: the engine and the app-call coordinator ask the same recorder. */
    val sharedMemo = IdMemo()

    /** The id the recorder gave the capture it just accepted (its "started" line), or null (an older recorder, or no answer). */
    fun startedId(diagnostics: String?): Long? {
        val r = read(diagnostics) ?: return null
        return r.id.takeIf { r.state == FinishLine.State.UNFINALISED && r.muxOk == null && r.eosOk == null }
    }

    fun atRelease(diagnostics: String?, expectedId: Long?, memo: IdMemo? = null, binder: Any? = null): AtRelease {
        val r = if (expectedId != null) read(diagnostics, expectedId) else read(diagnostics)
        if (r == null) return AtRelease(FinishState.UNKNOWN, waitLate = false, id = null)
        if (expectedId == null && memo != null && !memo.acceptNewer(r.id, binder)) return AtRelease(FinishState.UNKNOWN, false, null)
        return map(r)
    }

    fun atRelease(diagnostics: String?): AtRelease = read(diagnostics)?.let(::map) ?: AtRelease(FinishState.UNKNOWN, waitLate = false, id = null)

    private fun map(r: FinishLine.Reading): AtRelease = when {
        r.confirmed -> AtRelease(FinishState.FINALISED, false, r.id)
        r.state == FinishLine.State.FINALISED -> AtRelease(FinishState.UNFINALISED, false, r.id)
        r.state == FinishLine.State.FAILED && r.muxOk == null -> AtRelease(FinishState.UNFINALISED, false, r.id, finalNow = true, neverStarted = true)
        r.state == FinishLine.State.FAILED -> AtRelease(FinishState.UNFINALISED, true, r.id, finalNow = true)
        else -> AtRelease(FinishState.UNFINALISED, true, r.id)
    }

    /** True while session [id]'s file is still being finished, or no line for it can be read yet. */
    fun stillFinishing(diagnostics: String?, id: Long): Boolean {
        val r = read(diagnostics, id) ?: return true
        return r.state == FinishLine.State.UNFINALISED
    }

    /** The state after the late wait. [fileOpens] is asked only when the recorder did not confirm the finish. */
    fun afterLate(diagnostics: String?, id: Long, fileOpens: () -> Boolean): FinishState {
        val r = read(diagnostics, id)
        if (r != null && r.confirmed) return FinishState.FINALISED
        return if (fileOpens()) FinishState.UNFINALISED else FinishState.FAILED_RAW_KEPT
    }

    /**
     * What the app makes of a capture's stop. [STOPPED_BY_FINISH]: confirmed by its own line while the recorder reads busy with another
     * capture. The three STILL_RECORDING kinds say why the stop was not confirmed (logged, "log every unknown").
     */
    enum class StopVerdict(override val logKey: String) : com.baba.callvault.utils.safelog.LogKeyed {
        STOPPED("stopped"),
        STOPPED_BY_FINISH("own-finish"),
        STILL_RECORDING_NO_ID("no-own-id"),
        STILL_RECORDING_NO_OWN_LINE("no-own-line"),
        STILL_RECORDING_OWN_LINE_CURRENT("own-line-current");

        val stillRecording: Boolean get() = this != STOPPED && this != STOPPED_BY_FINISH

        /**
         * The recorder's speaker turns are this capture's only after a plain stop: once another capture was accepted, its start has
         * begun a new turn hold that races this capture's teardown, so they are not read (BabApps #693, M1) and the file gets none.
         */
        val speakerTurnsAreOwn: Boolean get() = this == STOPPED
    }

    /**
     * BabApps #693: is the capture [ownId] stopped, after its stop returned? The recorder's [recorderReadsRecording] flag is shared:
     * a carrier capture started the moment this one's stop cleared it reads true too. So this capture's own line decides first:
     * a final line (the encoder is done), or its line beside a newer capture's (a newer start was accepted, which needs this
     * capture's claim released). With no line for this capture (an older recorder, no id), the flag decides, as before.
     */
    fun stopVerdict(recorderReadsRecording: Boolean, diagnostics: String?, ownId: Long?): StopVerdict {
        if (!recorderReadsRecording) return StopVerdict.STOPPED
        if (ownId == null) return StopVerdict.STILL_RECORDING_NO_ID
        val own = read(diagnostics, ownId) ?: return StopVerdict.STILL_RECORDING_NO_OWN_LINE
        if (own.state != FinishLine.State.UNFINALISED) return StopVerdict.STOPPED_BY_FINISH
        val current = read(diagnostics)
        return if (current != null && current.id > ownId) StopVerdict.STOPPED_BY_FINISH else StopVerdict.STILL_RECORDING_OWN_LINE_CURRENT
    }

    /** The finish line of the capture's own health only: the recovery summary after its marker is free text and is never read. */
    private fun read(diagnostics: String?): FinishLine.Reading? = FinishLine.parse(CaptureRecoveryLog.split(diagnostics).first)
    private fun read(diagnostics: String?, id: Long): FinishLine.Reading? = FinishLine.parse(CaptureRecoveryLog.split(diagnostics).first, id)
}
