/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.HeldCapturesFact

/**
 * The no-call look for a stray capture (BabApps #396, GH #92: other apps record silence while CallVault shows Active). The
 * stuck-microphone heal runs only after a call, on a pending trigger or from Check again, so a stray that appears with no call at all
 * was never looked at. This decides what one idle look found; it acts on nothing (the heal policy is unchanged): the answer is one
 * always-on line naming the holder, so the reporter's log finally shows who holds the microphone.
 *
 * Unknown stays unknown: an unreadable op list, or a recorder that cannot say what it holds, says nothing and changes nothing.
 */
internal object IdleStrayCheck {

    /** At most one read per this long: the read asks the recorder to run its app-ops dump (a process spawn on the shell side). */
    const val MIN_GAP_MS = 20 * 60_000L

    enum class Verdict {
        /** A call or recording is up, or a heal check is already scheduled: not an idle moment, nothing read. */
        NOT_IDLE,

        /** The throttle held it back: nothing read. */
        TOO_SOON,

        /** The op list or the recorder's books could not be read: unknown, nothing said. */
        UNKNOWN,

        /** No microphone op, no held capture: nothing to say. */
        CLEAN,

        /** The recorder's uid holds a microphone op while no call runs and CallVault holds no capture: someone else holds the microphone. */
        OP_WITHOUT_OUR_CAPTURE,

        /** CallVault holds a capture (registry or handoff record or the app's proxy) while no call runs and no op is running. */
        CAPTURE_WITHOUT_OP,

        /** An op and a held capture, no call: the heal's own case; the heal looks at it after a call, and the line says both. */
        OP_AND_CAPTURE,
    }

    fun decide(
        callOrRecordingActive: Boolean,
        healCheckScheduled: Boolean,
        opsHeld: Int?,
        captures: HeldCapturesFact?,
        appProxyHeld: Boolean,
    ): Verdict {
        if (callOrRecordingActive || healCheckScheduled) return Verdict.NOT_IDLE
        if (opsHeld == null || captures == null) return Verdict.UNKNOWN
        val capture = captures.strayCount > 0 || appProxyHeld
        return when {
            opsHeld > 0 && capture -> Verdict.OP_AND_CAPTURE
            opsHeld > 0 -> Verdict.OP_WITHOUT_OUR_CAPTURE
            capture -> Verdict.CAPTURE_WITHOUT_OP
            else -> Verdict.CLEAN
        }
    }

    @Volatile private var lastReadAtMs: Long? = null
    @Volatile private var lastLoggedKey: String? = null

    /** True when a read may run now; the throttle starts here so an unreadable answer is not retried on every tick. */
    @Synchronized
    fun claimRead(nowMs: Long): Boolean {
        val last = lastReadAtMs
        if (last != null && nowMs - last in 0 until MIN_GAP_MS) return false
        lastReadAtMs = nowMs
        return true
    }

    /** True when [key] is a different finding from the last one logged (a clean look forgets it, so a recurrence is logged again). */
    @Synchronized
    fun shouldLog(key: String?): Boolean {
        if (key == null) { lastLoggedKey = null; return false }
        if (key == lastLoggedKey) return false
        lastLoggedKey = key
        return true
    }

    @Synchronized
    fun resetForTest() {
        lastReadAtMs = null
        lastLoggedKey = null
    }
}
