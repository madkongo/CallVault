/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.net.Uri
import com.baba.callvault.server.MicYield
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.utils.AppLogger

internal object VoipYieldNotice {
    /** Only positive subsecond audio needs to wait for publication and the minimum-duration decision. */
    fun prepare(context: Context, evidence: String?, saf: SafHelper.SafResult?): ((Boolean) -> Unit)? {
        if (evidence == null || !MicYield.wasYielded(evidence)) return null
        val ms = if (MicYield.packOf(evidence) == "QUIRK") runCatching {
            val file = saf?.stagingFile
            val uri = file?.let { Uri.fromFile(it) } ?: saf?.uri
            if (file != null && file.length() == 0L) 0L
            else uri?.let { AudioDecoder.durationMs(context, it).takeIf { duration -> duration > 0L } }
        }.onFailure { AppLogger.w("CV:VoipRec", "Could not measure yielded audio: ${it.javaClass.simpleName}") }.getOrNull() else null
        fun show(saved: Boolean) {
            runCatching {
                RecordingNotificationHelper(context).showErrorNotice(MicYield.noticeFor(evidence, ms, saved), NoticeRoute.APP)
            }.onFailure { AppLogger.w("CV:VoipRec", "Could not show microphone notice: ${it.javaClass.simpleName}") }
        }
        if (ms != null && ms in 1L..999L) return ::show
        show(false)
        return null
    }
}
