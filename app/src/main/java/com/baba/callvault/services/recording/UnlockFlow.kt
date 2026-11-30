/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

/**
 * The decision of [UnlockThenActActivity], with the platform behind small seams (W3-G13 §2.1, API 30).
 *
 * | The lock | What happens |
 * |---|---|
 * | not locked (or no secure lock) | the action is sent at once |
 * | locked, or unreadable | the system's unlock screen is asked for; its success sends the action, its cancel or error sends nothing |
 *
 * Nothing is sent unless the user passed the unlock, so a cancel never stops a recording. Whatever the outcome, [finish] runs
 * exactly once, in each callback and on the unlocked path (never from the side, so the unlock screen is never cut short).
 *
 * The request has an age limit, [MAX_WAIT_MS]: a bouncer left behind by the power key or Home may never deliver its cancel
 * (OEM keyguards differ), and a success hours later must not stop a call the user no longer asked to stop. On the limit the
 * request ends with nothing sent, and an answer that still arrives later than the limit is refused and written down.
 */
internal class UnlockFlow(
    private val reading: () -> LockReading,
    /** Asks for the unlock; false when the system has no way to ask. The callbacks arrive on the main thread. */
    private val requestUnlock: (onSucceeded: () -> Unit, onCancelled: () -> Unit, onError: () -> Unit) -> Boolean,
    /** Sends the action to its service marked as unlocked; the failure when the send threw, else null. */
    private val send: (action: String) -> Throwable?,
    private val report: (LockKind, UnlockOutcome) -> Unit,
    private val noKeyguard: (LockKind) -> Unit,
    private val sendFailed: (LockKind, Throwable) -> Unit,
    private val finish: () -> Unit,
    /** Milliseconds on a clock that never goes back (elapsedRealtime in the activity). */
    private val now: () -> Long = { 0L },
    /** Runs the block once, on the main thread, after the delay; the activity cancels it when it is destroyed. */
    private val armTimeout: (delayMs: Long, run: () -> Unit) -> Unit = { _, _ -> },
) {
    private var decided = false
    private var startedAt = 0L

    fun start(action: String?): Boolean {
        val kind = LockScreenActions.kindOf(action)
        if (action == null || kind == null) return false
        startedAt = now()
        if (reading() == LockReading.UNLOCKED) {
            sendAndFinish(action, kind, UnlockOutcome.ALREADY_UNLOCKED)
            return true
        }
        val asked = requestUnlock(
            { sendAndFinish(action, kind, UnlockOutcome.DONE) },
            { end(kind, UnlockOutcome.CANCELLED) },
            { end(kind, UnlockOutcome.ERROR) },
        )
        if (!asked) {
            noKeyguard(kind)
            finishOnce()
        } else {
            armTimeout(MAX_WAIT_MS) { end(kind, UnlockOutcome.TIMED_OUT) }
        }
        return true
    }

    /** The activity went away with no answer: nothing is sent. */
    fun abandoned(action: String?) {
        if (decided) return
        decided = true
        LockScreenActions.kindOf(action)?.let { report(it, UnlockOutcome.CANCELLED) }
    }

    private fun sendAndFinish(action: String, kind: LockKind, outcome: UnlockOutcome) {
        if (decided) return
        decided = true
        if (now() - startedAt > MAX_WAIT_MS) {
            report(kind, UnlockOutcome.TOO_LATE)
            finish()
            return
        }
        val failure = send(action)
        if (failure == null) report(kind, outcome) else sendFailed(kind, failure)
        finish()
    }

    private fun end(kind: LockKind, outcome: UnlockOutcome) {
        if (decided) return
        decided = true
        report(kind, outcome)
        finish()
    }

    private fun finishOnce() {
        if (decided) return
        decided = true
        finish()
    }

    companion object {
        /** How long the unlock request may stay open before it is dropped (the design's "about 60 s"). */
        const val MAX_WAIT_MS = 60_000L
    }
}
