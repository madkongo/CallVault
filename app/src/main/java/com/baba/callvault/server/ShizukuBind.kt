/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * How one Shizuku bring-up ended (W3-G05 §3.4). [RecorderBackend.ensureRunning] maps [ReadyBound] to true and every other value
 * to false, so its callers are unchanged; the switch and (later) G07-B's health read the value itself.
 *
 * For G07-B: only [StartFailed] and [BindTimedOut] are bind failures. [ModeChanged] and [LockTimedOut] are not, and must not be
 * counted as one. (§3.4's `DEFERRED_CALL_UP` was removed with `BringUpPurpose` in §14.0, H4; [LockTimedOut] is the seventh value:
 * another bring-up held the Shizuku lock past its wait, which today returned a bare false.)
 */
sealed class ShizukuBind(val code: String) {
    object ReadyBound : ShizukuBind("READY_BOUND")
    data class NotReady(val status: ShizukuStatus) : ShizukuBind("NOT_READY_${status.name}")
    object StartFailed : ShizukuBind("START_FAILED")
    object BindTimedOut : ShizukuBind("BIND_TIMED_OUT")
    object StaleRetiredOut : ShizukuBind("STALE_RETIRED_OUT")
    object ModeChanged : ShizukuBind("MODE_CHANGED")
    object LockTimedOut : ShizukuBind("LOCK_TIMED_OUT")

    override fun toString(): String = code
}

/**
 * The Shizuku counters that start again on every mode change (W3-G05 §3.4), called by the switch right after the mode write and by
 * the restore after it writes the source mode back. G07-B resets [ShizukuRecorderHealth] and the keep-alive's Shizuku streak here;
 * G06-D adds `ShizukuNoBinderStreak.reset()`.
 */
object ShizukuCounters {
    fun resetForModeChange() {
        ShizukuRecorderHealth.reset()
        com.baba.callvault.services.recording.DaemonKeepAliveService.shizukuRecovery.reset()
    }
}
