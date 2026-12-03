/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedResult

/**
 * The one place the app asks a stale recorder to start its successor (`handoverToInstalled`, AIDL first+48). [MIN_LEVEL] is the recorder API
 * level that has the method; a recorder that reports less is never sent the transaction (an older recorder would answer an unknown code with
 * an empty reply, and a later build may give the same code another meaning). Runs on the caller's bounded worker.
 */
internal object HandoverAsk {
    /** `RecorderServiceImpl.RECORDER_API_LEVEL` 2 is the first level with `handoverToInstalled`. */
    const val MIN_LEVEL = 2

    private class Reply(val text: String?)

    /**
     * The level read and the transaction have their OWN bounds (r2 Kotlin M5): the daemon's `ProcessBuilder.start()` can pass one second on a loaded
     * phone, and a start that is merely slow is not "no answer" (a counted failure that withdraws the nonce while the child already runs). A level
     * read that does not finish, throws or is refused is NO ANSWER (counted, tried again); a transaction that does not finish in its bound may have
     * started the child, so it is [SideloadHandoverRunner.Answer.StartUnconfirmed] and the arrival decides. A transaction that THROWS is no answer.
     */
    fun ask(
        service: IRecorderService, installedApk: String, nonce: String,
        calls: StaleCalls = StaleBinderCalls,
    ): SideloadHandoverRunner.Answer {
        val level = (calls.run(SideloadHandoverRunner.LEVEL_BOUND_MS) { service.recorderApiLevel() } as? BoundedResult.Done)?.value
            ?: return SideloadHandoverRunner.Answer.NoAnswer
        if (level < MIN_LEVEL) return SideloadHandoverRunner.Answer.Unsupported
        val reply = when (val r = calls.run(SideloadHandoverRunner.TRANSACT_BOUND_MS) { Reply(service.handoverToInstalled(installedApk, nonce)) }) {
            is BoundedResult.Done -> r.value
            BoundedResult.TimedOut -> return SideloadHandoverRunner.Answer.StartUnconfirmed
            else -> return SideloadHandoverRunner.Answer.NoAnswer // refused (an earlier call hangs), threw, no value
        }
        val text = reply.text
        return when {
            text == null -> SideloadHandoverRunner.Answer.Unsupported
            text == HandoverRefusal.ANSWER_STARTED -> SideloadHandoverRunner.Answer.Started
            else -> SideloadHandoverRunner.Answer.Refused(HandoverRefusal.codeOf(text))
        }
    }
}
