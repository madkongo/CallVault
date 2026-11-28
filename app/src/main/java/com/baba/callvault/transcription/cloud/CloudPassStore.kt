/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import com.baba.callvault.transcription.PassCheckpoint

/**
 * A cloud run's checkpoints, one per upload mode (G10-C K2): the key is (name, model, language, upload mode, …), and the
 * mode is known only once the run has chosen it, so each mode has its own file and a resume tries the mode it recorded.
 * [open] gives the session for a mode, or null when no checkpoint may be kept for this run.
 */
internal class CloudPassStore(private val open: (mode: String) -> PassCheckpoint.Session?) {
    private val sessions = HashMap<String, PassCheckpoint.Session?>()

    fun session(mode: String): PassCheckpoint.Session? = sessions.getOrPut(mode) { open(mode) }

    companion object {
        const val CONTAINER = "container"
        const val WAV = "wav"

        /** A whole-file upload that came back (r1 general M2): one pass, resumed with nothing sent. */
        const val WHOLE = "whole"
    }
}
