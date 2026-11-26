/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/**
 * "Playable" for the app-call publish gate and the cut-off rescue (BabApps #432 rounds 2-3): MediaExtractor opens the file, finds at
 * least one track, and either a duration above zero or a first sample that reads (some containers report no duration). Together with a FINALISED finish line (mux=ok) it is the only file the
 * coordinator publishes and then deletes from staging. Never throws; anything it cannot read is not playable.
 */
object PlayableFile {
    /** Test hook. */
    @Volatile internal var checkForTest: ((File) -> Boolean)? = null

    /** Pure: at least one track, and a duration above zero or a first sample that reads (round 3: some containers report no duration). */
    fun decide(trackCount: Int, durationUs: Long?, firstSampleBytes: Int): Boolean =
        trackCount >= 1 && ((durationUs ?: 0L) > 0L || firstSampleBytes > 0)

    fun check(file: File): Boolean {
        checkForTest?.let { return it(file) }
        return runCatching {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(file.path)
                val tracks = ex.trackCount
                if (tracks < 1) return@runCatching false
                val f = ex.getTrackFormat(0)
                val duration = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else null
                // The track is selected before its first sample is read.
                // A first sample exists when, with the track selected, the extractor stands on one (no buffer needed, round 4).
                val sample = if ((duration ?: 0L) > 0L) -1 else {
                    ex.selectTrack(0)
                    if (ex.sampleTime >= 0L) 1 else -1
                }
                decide(tracks, duration, sample)
            } finally {
                runCatching { ex.release() }
            }
        }.getOrDefault(false)
    }
}
