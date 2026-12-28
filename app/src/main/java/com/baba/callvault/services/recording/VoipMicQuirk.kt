/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.transcription.PassCheckpoint
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MicHealLines
import java.io.File

/** Start worker only. History describes a positive probe, never a reason to wait on a healthy call. */
internal object VoipMicQuirk {
    fun engage(markerDir: () -> File, pkg: String): SafeLine {
        val learned = runCatching {
            // One empty marker per package, outside settings export and device transfer.
            val marker = File(markerDir(), "voip-mic-${PassCheckpoint.sha256(pkg)}")
            marker.createNewFile()
        }.getOrNull()
        return when (learned) {
            true -> SafeLine.of(MicHealLines.MIC_WAIT_LEARNED, Arg.pkg(pkg))
            false -> SafeLine.of(MicHealLines.MIC_WAIT_KNOWN, Arg.pkg(pkg))
            null -> SafeLine.of(MicHealLines.MIC_WAIT_UNSTORED, Arg.pkg(pkg))
        }
    }
}
