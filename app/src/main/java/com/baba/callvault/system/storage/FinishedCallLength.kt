/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.waveform.WaveformDrawWorker
import com.baba.callvault.transcription.AudioDecoder

/**
 * BabApps #530: a finished call remembers the length of the audio it actually holds, read from the saved file when the call
 * ends (carrier call, app call, waiting-storage publish and repaired copy alike). The list prefers this stored length to the
 * call log's, so a recording that stopped early shows its real 5 s, not the call's 42 s.
 */
object FinishedCallLength {
    /**
     * Reads the saved file's own length once and stores it in the catalog row. Never throws; an unreadable or empty file stores
     * nothing (the row stays NULL, so the call log still answers as before) and says so in the always-on log. Call it off the
     * main thread, after the catalog row exists: it opens the file once, so it belongs to the call end, never to the list load.
     */
    suspend fun store(context: Context, name: String, uri: Uri, probe: (Context, Uri) -> Long = AudioDecoder::durationMs) =
        RescuedDuration.store(context, name, uri, probe)

    /**
     * The call end's two follow-ups for a catalogued recording, in one call so the call-end files stay within their size ceiling:
     * draw the waveform, then read the length. The length comes second so it never delays what the user waits for.
     */
    suspend fun waveformAndLength(context: Context, name: String, uri: Uri) {
        WaveformDrawWorker.enqueue(context, name, uri)
        store(context, name, uri)
    }
}
