/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Why an app-call start was refused, in its OWN field, stamped with the start attempt it belongs to (G03-A r2, Kotlin M1).
 *
 * It never rides the capture-diagnostics slot, so a refusal can never touch a live or finishing capture's diagnostics or
 * finish line. Every `startVoipRecording` begins a new attempt, which clears the old reason, so a reason can only describe
 * the attempt that wrote it. The app learns the attempt number just before it starts ([ATTEMPT_KEY]) and accepts a
 * reason ([REFUSAL_KEY]) only for the next number, its own. Read through `diagnosticDump`, so no AIDL change; an older
 * recorder answers neither key and the app treats the refusal as generic.
 */
internal class StartRefusals {

    data class Refusal(val attempt: Long, val reason: String)

    @Volatile private var attempt = 0L
    @Volatile private var refusal: Refusal? = null

    /** The last attempt number handed out (the app's next start will be this + 1). */
    fun current(): Long = attempt

    /** A new start attempt begins: any earlier reason is gone. Returns its number. */
    @Synchronized
    fun begin(): Long {
        refusal = null
        attempt += 1
        return attempt
    }

    /** Only the current attempt may write its reason; a late writer of an older attempt is ignored. */
    @Synchronized
    fun refuse(attempt: Long, reason: String) {
        if (attempt == this.attempt) refusal = Refusal(attempt, reason)
    }

    /** `<attempt>:<reason>`, or "" when the current attempt was not refused with a reason. */
    fun answer(): String = refusal?.let { "${it.attempt}:${it.reason}" } ?: ""

    companion object {
        const val ATTEMPT_KEY = "voip_start_attempt"
        const val REFUSAL_KEY = "voip_start_refusal"
        const val TOO_LATE = "too_late"

        /** True only when [answer] is a TOO_LATE refusal of exactly [expectedAttempt]. */
        fun isTooLateFor(answer: String?, expectedAttempt: Long?): Boolean {
            if (answer == null || expectedAttempt == null) return false
            val n = answer.substringBefore(':', "").toLongOrNull() ?: return false
            return n == expectedAttempt && answer.substringAfter(':') == TOO_LATE
        }

        /** The attempt number the app's next start will get, from the [ATTEMPT_KEY] answer; null for an older recorder. */
        fun nextAttempt(attemptAnswer: String?): Long? = attemptAnswer?.trim()?.toLongOrNull()?.plus(1)
    }
}
