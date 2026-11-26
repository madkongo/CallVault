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
 */
object RecorderFinish {
    data class AtRelease(val state: FinishState, val waitLate: Boolean, val id: Long?)

    fun atRelease(diagnostics: String?): AtRelease {
        val r = read(diagnostics) ?: return AtRelease(FinishState.UNKNOWN, waitLate = false, id = null)
        return when {
            r.confirmed -> AtRelease(FinishState.FINALISED, false, r.id)
            r.state == FinishLine.State.FINALISED -> AtRelease(FinishState.UNFINALISED, false, r.id)
            else -> AtRelease(FinishState.UNFINALISED, true, r.id)
        }
    }

    /** True while session [id]'s file is still being finished, or no line for it can be read yet. */
    fun stillFinishing(diagnostics: String?, id: Long): Boolean {
        val r = read(diagnostics) ?: return true
        return r.id != id || r.state == FinishLine.State.UNFINALISED
    }

    /** The state after the late wait. [fileOpens] is asked only when the recorder did not confirm the finish. */
    fun afterLate(diagnostics: String?, id: Long, fileOpens: () -> Boolean): FinishState {
        val r = read(diagnostics)?.takeIf { it.id == id }
        if (r != null && r.confirmed) return FinishState.FINALISED
        return if (fileOpens()) FinishState.UNFINALISED else FinishState.FAILED_RAW_KEPT
    }

    /** The finish line of the capture's own health only: the recovery summary after its marker is free text and is never read. */
    private fun read(diagnostics: String?): FinishLine.Reading? = FinishLine.parse(CaptureRecoveryLog.split(diagnostics).first)
}
