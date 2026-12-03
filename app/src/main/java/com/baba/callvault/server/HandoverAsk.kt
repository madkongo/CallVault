/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The one place the app asks a stale recorder to start its successor (`handoverToInstalled`, AIDL first+48). [MIN_LEVEL] is the recorder API
 * level that has the method; a recorder that reports less is never sent the transaction (an older recorder would answer an unknown code with
 * an empty reply, and a later build may give the same code another meaning). Runs on the caller's bounded worker.
 */
internal object HandoverAsk {
    /** `RecorderServiceImpl.RECORDER_API_LEVEL` 2 is the first level with `handoverToInstalled`. */
    const val MIN_LEVEL = 2

    fun ask(service: IRecorderService, installedApk: String, nonce: String): SideloadHandoverRunner.Answer {
        // A level read that throws is NO ANSWER (counted, tried again at the next trigger), never "unsupported" for the pid's lifetime.
        val level = try { service.recorderApiLevel() } catch (e: Exception) { return SideloadHandoverRunner.Answer.NoAnswer }
        if (level < MIN_LEVEL) return SideloadHandoverRunner.Answer.Unsupported
        val text = runCatching { service.handoverToInstalled(installedApk, nonce) }.getOrElse { "threw" }
        return when {
            text == null -> SideloadHandoverRunner.Answer.Unsupported
            text == HandoverRefusal.ANSWER_STARTED -> SideloadHandoverRunner.Answer.Started
            text == "threw" -> SideloadHandoverRunner.Answer.NoAnswer
            else -> SideloadHandoverRunner.Answer.Refused(HandoverRefusal.codeOf(text))
        }
    }
}
