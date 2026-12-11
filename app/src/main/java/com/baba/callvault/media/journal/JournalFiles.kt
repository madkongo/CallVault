/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.media.journal

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import android.content.Context
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.repair.CaptureClock
import java.io.File

/**
 * Creates the journal beside an AAC staged or waiting recording (G02-E §2b, L3), at the same moment and on the same thread as the
 * recording's own file (already off main). The preamble is written with no fsync (G16 H2: nothing new may block the call path); the
 * boot count is the process's cached one (null → -1, no provider read). Any failure means no journal, never a blocked start:
 * `journal: off reason=<class>`.
 */
object JournalFiles {
    fun isAac(mimeType: String?): Boolean = mimeType == MediaFormat.MIMETYPE_AUDIO_AAC

    /** The journal's write fd (never O_APPEND, #561), its offset after the preamble, or null (not AAC, or it could not be made; then the file is removed). */
    fun open(context: Context, recording: File, mimeType: String?, elapsed: Long = CaptureClock.elapsedMs()): ParcelFileDescriptor? {
        if (!isAac(mimeType)) return null
        val file = AacJournal.fileFor(recording)
        var pfd: ParcelFileDescriptor? = null
        try {
            // #561: never O_APPEND. Samsung One UI 9 (December 2026) and the OP12 refuse to pass an O_APPEND app-file fd to the recorder
            // (shell uid): the binder start fails and the call is not recorded. Opened like the recording's own fd (read-write, which every
            // phone passes), and the preamble is written THROUGH this fd, so the shared offset sits right after it and the recorder's
            // sequential writes follow it. The stream is not closed: it does not own the fd, which passes to the caller.
            pfd = ParcelFileDescriptor.open(
                file, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
            )
            java.io.FileOutputStream(pfd.fileDescriptor).write(AacJournal.preamble(CaptureClock.cachedBootCount() ?: -1, elapsed))
            return pfd.also { pfd = null } // ownership passes to the caller
        } catch (e: java.io.IOException) {
            off(context, file, e)
        } catch (e: SecurityException) {
            off(context, file, e)
        } finally {
            runCatching { pfd?.close() } // only when it did not reach the caller
        }
        return null
    }

    private fun off(context: Context, file: File, e: Exception) {
        runCatching { file.delete() }
        CallEndLog.record(context, SafeLine.of(SystemLines.JRN_OFF, Arg.failure(e)))
    }
}
