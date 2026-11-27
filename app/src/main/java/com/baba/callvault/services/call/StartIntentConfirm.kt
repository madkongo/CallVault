/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

/**
 * Sweep M6: the call's start command was marked as sent even when Android refused it, and "sent" only ever meant Android took the
 * intent, never that the phone-call service handled it. Every later event of the call was then skipped as a duplicate, so a call
 * whose first start was refused, or whose service died before handling it, got no second attempt.
 *
 * Now: a refused start leaves the call open for ONE re-send at the next phone-state change; a start Android took must be confirmed
 * by the service ([com.baba.callvault.services.recording.RecordingForegroundService.lastCallCommandHandledAtMs]) within
 * [CONFIRM_GRACE_MS], else it too is re-sent once at the next change. One re-send per call at most, each one logged. A duplicate
 * START that does reach the service is dropped there while a start runs (C86), so a re-send never makes a second recording.
 */
object StartIntentConfirm {

    /** How long the service has to handle a start Android took before it counts as unconfirmed. */
    const val CONFIRM_GRACE_MS = 1_500L

    /** What the session does after a send. */
    enum class AfterSend {
        /** Android took it: the call is locked (no re-evaluation), the service is expected to confirm. */
        LOCK,

        /** First refusal: not locked; the next phone-state change evaluates and sends again, once. */
        RETRY_ONCE,

        /** The re-send was refused too: locked, nothing more is sent for this call. */
        GIVE_UP,
    }

    fun afterSend(sent: Boolean, refusalsBefore: Int): AfterSend = when {
        sent -> AfterSend.LOCK
        refusalsBefore == 0 -> AfterSend.RETRY_ONCE
        else -> AfterSend.GIVE_UP
    }

    /**
     * Whether a start Android took must be sent again: never handled by the service within the grace, and not re-sent already.
     * A handled-at of 0 (the service never handled one in this process) is "not handled".
     */
    fun resendUnconfirmed(sentAtMs: Long, handledAtMs: Long, alreadyResent: Boolean, nowMs: Long): Boolean =
        !alreadyResent && sentAtMs > 0 && handledAtMs < sentAtMs && nowMs - sentAtMs >= CONFIRM_GRACE_MS
}
