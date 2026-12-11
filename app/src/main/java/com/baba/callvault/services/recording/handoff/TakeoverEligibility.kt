/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

/** What the call-state signals say (coordinator D-4): only a POSITIVE read is a call, and a conflict or no read is never one. */
enum class CallRead {
    UP, NOT_UP, UNKNOWN;

    companion object {
        /**
         * Telecom in-call or telephony not idle, and the other not saying the opposite. One true and one false is a conflict (UNKNOWN); no
         * signal read is UNKNOWN; both false is NOT_UP. The audio mode only supports, so it is not an input here.
         */
        fun of(telecomInCall: Boolean?, telephonyNotIdle: Boolean?): CallRead = when {
            telecomInCall == null && telephonyNotIdle == null -> UNKNOWN
            telecomInCall == true && telephonyNotIdle != false -> UP
            telephonyNotIdle == true && telecomInCall != false -> UP
            telecomInCall == false && telephonyNotIdle != true -> NOT_UP
            telephonyNotIdle == false && telecomInCall != true -> NOT_UP
            else -> UNKNOWN
        }
    }
}

/** Why a takeover was not tried (design §3.2 step 3); the first refusal wins, in this order. */
enum class SkipCode {
    SINK_LOST, RESILIENT_UNAVAILABLE, NOT_CURRENT, STOPPING, CALL_NOT_UP, CALL_UNKNOWN, SINK_BUSY, SINK_UNKNOWN, SHIZUKU_HOST, RECORDER_DOWN, RECORDER_OLD, CAP_SPENT, OTHER_CAPTURE, SWITCHED_OFF,
}

/** Whether the recording's pipe is drained (FIONREAD on a dup of the encoder's read end). */
enum class SinkRead { DRAINED, BUSY, UNKNOWN }

/** Where the recorder stands: alive and new enough, down, or too old to know `takeOverCapture`. */
enum class RecorderRead { OK, DOWN, OLD }

/**
 * The takeover's eligibility (G02-D2, design §3.2 step 3): pure and cheap, so every row of the order is a test. Any refusal gives
 * today's tail. Each input was read just now by the caller; an unread value is its UNKNOWN, never the permissive answer.
 */
object TakeoverEligibility {
    class Inputs(
        val endClass: EndClass,
        /** The same capability check resilient recording uses (`ModeCapability.RESILIENT_RECORDING`): a takeover only continues a handoff capture. */
        val resilientAvailable: Boolean,
        val sessionCurrent: Boolean,
        val stopping: Boolean,
        val call: CallRead,
        val sink: SinkRead,
        val shizukuHost: Boolean,
        val recorder: RecorderRead,
        val takeoverAlreadyTried: Boolean,
        val appCallRecording: Boolean,
    )

    fun decide(i: Inputs): SkipCode? = when {
        i.endClass != EndClass.SOURCE -> SkipCode.SINK_LOST
        !i.resilientAvailable -> SkipCode.RESILIENT_UNAVAILABLE
        !i.sessionCurrent -> SkipCode.NOT_CURRENT
        i.stopping -> SkipCode.STOPPING
        i.call == CallRead.NOT_UP -> SkipCode.CALL_NOT_UP
        i.call == CallRead.UNKNOWN -> SkipCode.CALL_UNKNOWN
        i.sink == SinkRead.BUSY -> SkipCode.SINK_BUSY
        i.sink == SinkRead.UNKNOWN -> SkipCode.SINK_UNKNOWN
        i.shizukuHost -> SkipCode.SHIZUKU_HOST
        i.recorder == RecorderRead.DOWN -> SkipCode.RECORDER_DOWN
        i.recorder == RecorderRead.OLD -> SkipCode.RECORDER_OLD
        i.takeoverAlreadyTried -> SkipCode.CAP_SPENT
        i.appCallRecording -> SkipCode.OTHER_CAPTURE
        else -> null
    }
}
