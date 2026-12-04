/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callswitch

/** The #393 bounds, all in one place (design W5-G02-D3 r1.1 §2.6). Starting values: D3-2 calibrates them on the owner's VoWiFi phone and the OP9 (V-10). */
object SwitchThresholds {
    /** The recorder API level that has `switchCallSource` and a COMPOSITE takeover (slot first+50). The app sends nothing to a lower one (L4). Equal to RecorderServiceImpl.RECORDER_API_LEVEL. */
    const val MIN_RECORDER_LEVEL = 4

    const val LOST_FAR_MS = 3_000L
    const val DECLARE_MS = 20_000L
    const val PROBE_ACTIVE_MS = 6_000L
    const val PROBE_MIN_SINK_SOUND_MS = 2_000L
    const val MAX_PROBES = 6

    /** A probe that heard nothing, or could not run, and a switch that was refused or unknown, are tried again after this long, up to [MAX_PROBES] probes in all (r5 H3, design §2.2 point 8). */
    const val PROBE_RETRY_MS = 4_000L
    const val MAX_SWITCHES = 6
    const val SWITCH_BACKOFF_MS = 10_000L

    /** VOICE_CALL's far channel had sound within this long: the far side may switch back to it. */
    const val VC_FAR_RECENT_SOUND_MS = 2_000L

    /** A far candidate's HEARD within this long carries over to the gate. */
    const val CARRY_HEARD_MS = 10_000L

    const val NEAR_R_FAR = 0.6
    const val NEAR_R_NEAR = 0.3
    const val NEAR_LAG_MAX_MS = 300
    const val ENVELOPE_HOP_MS = 20
    const val ENVELOPE_WINDOW_MS = 100

    /** The recorder's player-uid read period while the sink is open (F3). Event-driven detection is not possible from the shell without a hidden-AIDL callback stub, so it polls this fast. */
    const val PLAYER_POLL_MS = 200L

    /** The bound of one player-uid read. A read that does not answer within it is a FAILED read, never "no player". */
    const val PLAYER_READ_BOUND_MS = 150L

    /**
     * How long the far channel's samples are held before they are committed to the encoder (F3, owner decision: prevention, not "up to 1 s of foreign audio").
     * It must exceed the poll period plus the read bound, so a player that appears between two reads is seen before any of its audio is committed.
     */
    const val FAR_HOLD_MS = 600L

    /**
     * The composite's output runs this far behind capture time, near and far together (F3): longer than the hold, one poll and one read, so a far slot is
     * verified (or zeroed) before its time to leave. A recorder that dies loses at most this much of the call's tail; the capture before it is already out.
     */
    const val COMPOSITE_DELAY_MS = FAR_HOLD_MS + PLAYER_POLL_MS + PLAYER_READ_BOUND_MS + 50L

    /** The composite's queue may hold the delay plus this much before the oldest slots leave regardless of their stamp (r5 M4). */
    const val COMPOSITE_QUEUE_SLACK_MS = 1_000L

    /** The held window is never longer than this: a stalled reader zeroes the oldest samples, it never commits them unverified. */
    const val FAR_HOLD_MAX_MS = 3_000L

    const val K1_RECORDER_DEADLINE_MS = 3_500L
    const val K1_APP_BOUND_MS = 5_000L
    const val K2_APP_BOUND_MS = 2_000L
    const val PROBE_APP_BOUND_MS = 8_000L

    /** The longest the route waits for ONE answer of the recorder that is not a probe (r5 Kotlin M4): a wedged recorder costs the route this much per ask, never the rest of the call. */
    const val ASK_APP_BOUND_MS = 4_000L
    const val SEGMENT_FLUSH_MS = 1_000L

    /** 2.5.1's shipped window for the R1-1 carve-out (WifiCallRoute.SWITCH_WINDOW_MS), copied, not shared, so the old route can be removed. */
    const val SHIPPED_MIC_WINDOW_MS = 5_000L
    const val SHIPPED_MIC_NO_SIDE_MS = 1_500L
}
