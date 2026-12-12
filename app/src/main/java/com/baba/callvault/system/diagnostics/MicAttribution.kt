/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

/**
 * Who an open capture or a running mic app-op of a given uid may belong to, by who the recorder runs as (G12-B, design
 * W3-G12 §3.6, N2-111). Only "another app" is said positively, and only for a uid that is neither root nor the shell user:
 * a capture of uid 0 or 2000 is CallVault's recorder in one mode and something else in the other, and unknown when the
 * recorder's uid could not be read.
 *
 * | Recorder | uid 2000 | uid 0 | another uid |
 * |---|---|---|---|
 * | [RecorderUid.SHELL] | the section's own wording for CallVault's capture | [ROOT_NOT_OURS] | [ANOTHER_APP] |
 * | [RecorderUid.ROOT] | [SHELL_NOT_OURS] | [ROOT_OURS] | [ANOTHER_APP] |
 * | [RecorderUid.UNKNOWN] | [MAYBE_OURS] | [MAYBE_OURS] | [ANOTHER_APP] |
 */
object MicAttribution {

    const val SHELL_UID = "2000"
    const val ROOT_UID = "0"

    const val ROOT_NOT_OURS = "root: not CallVault's recorder (it runs as shell)"
    const val SHELL_NOT_OURS = "shell: not CallVault's recorder here (it runs as root); adbd or another adb tool"
    const val ROOT_OURS = "root: CallVault's recorder or a root daemon"
    const val MAYBE_OURS = "may be CallVault's (recorder uid unknown)"
    const val ANOTHER_APP = "another app"

    /** Whether [uid] is root or the shell user, the two uids a recorder of ours can run as. */
    fun isPrivileged(uid: String): Boolean = uid == SHELL_UID || uid == ROOT_UID

    /** Whether [uid] is the recorder's own uid in this mode (never true when the recorder's uid is unknown). */
    fun isRecorders(uid: String, recorder: RecorderUid): Boolean = recorder.uid?.toString() == uid

    /** The label for [uid]; [ourShellLabel] is the section's wording for a shell-uid capture under a shell recorder. */
    fun label(uid: String, recorder: RecorderUid, ourShellLabel: String): String = when {
        !isPrivileged(uid) -> ANOTHER_APP
        recorder == RecorderUid.UNKNOWN -> MAYBE_OURS
        recorder == RecorderUid.SHELL -> if (uid == SHELL_UID) ourShellLabel else ROOT_NOT_OURS
        else -> if (uid == ROOT_UID) ROOT_OURS else SHELL_NOT_OURS
    }

    /** The recorder's uid as the verdict line says it. */
    fun recorderWords(recorder: RecorderUid): String = when (recorder) {
        RecorderUid.SHELL -> "uid $SHELL_UID (shell)"
        RecorderUid.ROOT -> "uid $ROOT_UID (root)"
        RecorderUid.UNKNOWN -> "an unknown uid"
    }
}
