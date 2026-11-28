/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines


/**
 * What a non-zero whisper pass means (G10 §2.1, r2 M1). Asked only after a pass returned non-zero:
 *
 * | token | native flag | answer |
 * |---|---|---|
 * | interrupted (any reason) | any | interrupted: the runner decides from the token (§2.5) |
 * | clear | set | `SystemStop(SPURIOUS_ABORT)` on the token, logged: resumable, never a failed pass |
 * | clear | clear | not interrupted: a real failure (`PassFailedException`, C42) |
 */
object EngineAbortCheck {

    const val SPURIOUS_ABORT = "SPURIOUS_ABORT"

    fun isInterrupted(token: RunToken, handover: NativeHandover, log: (SafeLine) -> Unit): Boolean {
        if (token.isInterrupted) return true
        val nativeSet = runCatching { handover.abortWasSet() }.getOrDefault(false)
        if (!nativeSet) return false
        token.interrupt(Interrupt.SystemStop(SPURIOUS_ABORT))
        log(SafeLine.of(LibraryLines.SPURIOUS_NATIVE_ABORT, Arg.code(token.kind), token.passLabelArg))
        return true
    }
}
