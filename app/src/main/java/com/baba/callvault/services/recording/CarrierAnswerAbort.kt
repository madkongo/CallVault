/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog

/**
 * Sweep H3: "a phone call was answered, end the app-call recording" used to be a fire-and-forget `startService` to the keep-alive.
 * Its failure went to the debug log only, it was handled before the keep-alive's `sync()` (a cold detector returned at once), and two
 * service starts to two services are not proven to arrive in order. When it was lost, the phone call's start found the recorder busy
 * with the app call and the phone call was not recorded.
 *
 * Now the stop is done in process: the detector's own abort ([VoipArmState.abortForCarrierCall]), run synchronously when the caller
 * is on the main thread (it is: the phone-state broadcast), so it is done before the phone-call service's start is handled, which is
 * posted to the same looper later. With no detector registered, the app-call recording is ended through the coordinator directly.
 * Every outcome is one always-on line. The phone-call start's own bounded wait for the release (C1, `admitStart`) is unchanged.
 */
object CarrierAnswerAbort {

    enum class Via { DETECTOR, COORDINATOR, FAILED }

    fun signal(
        context: Context,
        detectorAbort: (() -> Unit)? = VoipArmState.abortForCarrierCall,
        endCoordinator: () -> Unit = { VoipRecordingCoordinator.endInBackground(context, android.os.SystemClock.elapsedRealtime()) },
    ): Via {
        val via = runCatching {
            if (detectorAbort != null) {
                detectorAbort()
                Via.DETECTOR
            } else {
                endCoordinator()
                Via.COORDINATOR
            }
        }.getOrElse { Via.FAILED }
        CallEndLog.record(
            context,
            when (via) {
                Via.DETECTOR -> "H3: phone call answered during an app-call recording; the app call was ended in process by its detector"
                Via.COORDINATOR -> "H3: phone call answered during an app-call recording; no detector registered, the app call was ended through its coordinator"
                Via.FAILED -> "H3: phone call answered during an app-call recording; ending the app call FAILED, the phone call's start may find the recorder busy"
            },
        )
        return via
    }
}
