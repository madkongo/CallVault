/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.media.AudioManager
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * Evidence for R37, and nothing more: whether a transcription starts while a call is up.
 *
 * Whisper runs on up to six threads in the same process as the call services. Whether that costs a call any audio
 * is unproven, and yielding to a call would rest on [AudioManager.getMode] being back to normal after every call on
 * every phone, which has not been checked. So the behaviour is not changed; one line goes to the always-on log each
 * time a recording starts with the audio mode away from normal, so a report can show how often it happens.
 */
internal object TranscriptionCallOverlap {

    /** The always-on line for a transcription starting with the audio mode [audioMode], or null when it is normal or unknown. */
    fun lineFor(displayName: String, audioMode: Int?): SafeLine? {
        if (audioMode == null || audioMode == AudioManager.MODE_NORMAL) return null
        val name = Arg.recording(displayName)
        return when (audioMode) {
            AudioManager.MODE_RINGTONE -> SafeLine.of(LibraryLines.CALL_OVERLAP_RINGTONE, name)
            AudioManager.MODE_IN_CALL -> SafeLine.of(LibraryLines.CALL_OVERLAP_IN_CALL, name)
            AudioManager.MODE_IN_COMMUNICATION -> SafeLine.of(LibraryLines.CALL_OVERLAP_IN_COMMUNICATION, name)
            AudioManager.MODE_CALL_SCREENING -> SafeLine.of(LibraryLines.CALL_OVERLAP_SCREENING, name)
            else -> SafeLine.of(LibraryLines.CALL_OVERLAP_OTHER_MODE, name, Arg.status(audioMode))
        }
    }
}
