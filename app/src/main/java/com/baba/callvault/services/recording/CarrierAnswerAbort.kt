/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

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
 * posted to the same looper later. With no detector registered, or a detector that held no app call while the app-call recorder
 * still records (review L3), the recording is ended through the coordinator directly. Every outcome is one always-on line, worded
 * from what actually happened. The phone-call start's own bounded wait for the release (C1, `admitStart`) is unchanged.
 */
object CarrierAnswerAbort {

    enum class Via {
        /** The detector ended the app call it held. */
        DETECTOR,

        /** The app-call recording's stop was begun through the coordinator (no detector, or one that held no call). */
        COORDINATOR,

        /** Nothing records an app call any more: there was nothing to end. */
        NOTHING_RECORDING,

        /** Called off the main thread: the detector's abort was posted and has not run yet. */
        POSTED,

        /** Ending it threw. */
        FAILED,
    }

    /** The coordinator's stop for an answered phone call; replaced in tests only (the real one stops a real capture). */
    @Volatile
    internal var coordinatorEnd: (Context) -> Unit = { VoipRecordingCoordinator.endInBackground(it, android.os.SystemClock.elapsedRealtime()) }

    /**
     * @param detectorAbort the registered detector's abort: true when it ended a held app call, false when it held none, null when
     *   posted. Null when no detector is registered.
     * @param isRecording whether the app-call recorder records now, read after the detector's answer (review L3): a recording the
     *   detector does not hold (a stale episode, a start from elsewhere) is ended through the coordinator, never trusted to be over.
     */
    fun signal(
        context: Context,
        detectorAbort: (() -> Boolean?)? = VoipArmState.abortForCarrierCall,
        isRecording: () -> Boolean = { VoipRecordingCoordinator.isRecording },
        endCoordinator: () -> Unit = { coordinatorEnd(context) },
    ): Via {
        var detectorHeldNone = false
        val via = runCatching {
            val ended = detectorAbort?.invoke()
            detectorHeldNone = detectorAbort != null && ended == false
            when {
                ended == true -> Via.DETECTOR
                detectorAbort != null && ended == null -> Via.POSTED
                !isRecording() -> Via.NOTHING_RECORDING
                else -> {
                    endCoordinator()
                    Via.COORDINATOR
                }
            }
        }.getOrElse { Via.FAILED }
        val detector = when {
            detectorAbort == null -> "no detector registered"
            detectorHeldNone -> "the detector held no app call"
            else -> null
        }
        CallEndLog.record(context, "H3: phone call answered during an app-call recording; " + line(via, detector))
        return via
    }

    /** Worded from what happened, never "ended" when nothing was (review L3). */
    private fun line(via: Via, detector: String?): String = when (via) {
        Via.DETECTOR -> "the app call was ended in process by its detector"
        Via.COORDINATOR -> "$detector; the app-call recording's stop was begun through its coordinator"
        Via.NOTHING_RECORDING -> "$detector, and nothing records an app call any more; nothing to end"
        Via.POSTED -> "the detector's stop was posted to its thread (not on the main thread); not confirmed before the phone call's start"
        Via.FAILED -> "ending the app call FAILED, the phone call's start may find the recorder busy"
    }
}
