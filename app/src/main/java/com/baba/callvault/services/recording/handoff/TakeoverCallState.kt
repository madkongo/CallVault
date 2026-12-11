/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import com.baba.callvault.services.recording.CallGuardSampler

/**
 * Mute and hold as the takeover's gate needs them (G02-D2, design §3.5b, L3): NO new binder read. The service's own once-a-second guard
 * tick already reads the microphone mute and (while a channel is at zeros) the call's hold state; it hands each result here, and the relay
 * reads this value per window. A reading older than [FRESH_MS], or none yet, is UNREADABLE: the window does not count (never "clear").
 */
object TakeoverCallState {
    /** A span a tick extended within this long ago is "now" (the tick runs every second; a moment of slack). */
    const val FRESH_MS = 2_500L

    @Volatile private var tickAtMs = 0L
    @Volatile private var muted = false
    @Volatile private var held = false
    @Volatile private var holdUnreadable = false

    /** Called by the service's guard loop after each tick, on its own thread. */
    fun note(seen: CallGuardSampler.Seen, nowMs: Long) {
        muted = seen.muteSpans.lastOrNull()?.let { nowMs - it.toMs <= FRESH_MS } == true
        held = seen.holdSpans.lastOrNull()?.let { nowMs - it.toMs <= FRESH_MS } == true
        holdUnreadable = seen.holdUnknownSpans.lastOrNull()?.let { nowMs - it.toMs <= FRESH_MS } == true
        tickAtMs = nowMs
    }

    /** What the window now being filled may count as. */
    fun state(nowMs: Long): CountState = when {
        tickAtMs == 0L || nowMs - tickAtMs > FRESH_MS * 2 -> CountState.UNREADABLE
        muted -> CountState.MUTED
        held -> CountState.HELD
        holdUnreadable -> CountState.UNREADABLE
        else -> CountState.COUNT
    }

    fun resetForTest() { tickAtMs = 0L; muted = false; held = false; holdUnreadable = false }
}
