/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.templates.SwitchLines

/**
 * Where a recorder's APK came from, as one of A2's closed words (installed, pushed, other), never its path (BabApps #484 SJ2, the launcher's
 * `apk=` carry). A path that names no CallVault APK is `other`; no path at all (a recorder too old to say) is `unreadable`.
 */
internal object ApkKindWord {
    fun of(path: String?, installedPath: String): Arg = when {
        path.isNullOrBlank() -> SwitchWords.word(SwitchLines.SW_L_UNREADABLE)
        else -> SwitchWords.word(kind(path, installedPath))
    }

    /** `installed` only for this install's own APK (its `sourceDir`, matched exactly); a path under a staging folder is `pushed`; anything else `other`. */
    internal fun kind(path: String, installedPath: String): SwitchLines = when {
        path == installedPath -> SwitchLines.SW_PS_APK_INSTALLED
        path.startsWith("/data/local/tmp") || path.startsWith("/sdcard") || path.startsWith("/storage/") -> SwitchLines.SW_PS_APK_PUSHED
        else -> SwitchLines.SW_PS_APK_OTHER
    }

    /** `RecorderBackend`'s "running from {}": the word, or the old "a build too old to say" when the host has no answer. */
    fun orTooOld(path: String?, installedPath: String): Arg =
        if (path == null) Arg.line(SafeLine.of(SetupLines.RB_APK_TOO_OLD)) else of(path, installedPath)
}
