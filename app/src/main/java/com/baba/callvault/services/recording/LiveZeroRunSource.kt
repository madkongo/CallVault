/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.DeadObjectException
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.server.RecorderConnection

/** The live exact-zero run of the capture in progress: in process for the handoff encoder, over the binder for the recorder's direct capture. */
object LiveZeroRunSource {

    private const val READ_CAP_MS = 1_500L

    /** ms of the current zero run, [LiveCaptureZeroRun.NONE] when there is no capture, [LiveCaptureZeroRun.UNSUPPORTED] for a recorder without the getter. Blocking. */
    fun read(): Long {
        val local = LiveCaptureZeroRun.read()
        if (local >= 0) return local
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
            ?: return LiveCaptureZeroRun.NONE
        return when (val outcome = BoundedCall.run("cv-live-zero-run", READ_CAP_MS) { recorder.liveZeroRunMs() }) {
            is BoundedResult.Done -> outcome.value.takeIf { it >= 0 } ?: LiveCaptureZeroRun.NONE
            is BoundedResult.Threw -> if (outcome.error is DeadObjectException) LiveCaptureZeroRun.NONE else LiveCaptureZeroRun.UNSUPPORTED
            else -> LiveCaptureZeroRun.NONE
        }
    }
}
