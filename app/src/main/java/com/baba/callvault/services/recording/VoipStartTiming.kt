/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines

/**
 * The always-on line for how long the work before an app call's capture opened took (review C108).
 *
 * G03-A (#255): only the identity read (and, for a skip candidate, the confirm wait of §2.3) runs before the capture now;
 * the caller is read after it opened, so it never delays the capture. Logging only.
 */
object VoipStartTiming {
    /** [line] as a typed line (#484 R2): the same words, the two times with their unit. */
    fun safeLine(identityMs: Long, confirmMs: Long): SafeLine =
        SafeLine.of(VoipLines.START_TIMING, Arg.ms(identityMs.coerceAtLeast(0L)), Arg.ms(confirmMs.coerceAtLeast(0L)))

    fun line(identityMs: Long, confirmMs: Long): String {
        val identity = identityMs.coerceAtLeast(0L)
        val confirm = confirmMs.coerceAtLeast(0L)
        return "app call start: before the capture opened, the identity read took $identity ms and the skip confirm wait $confirm ms; " +
            "the caller is read after it opened"
    }
}
