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
 * "Playable" for the app-call publish gate (BabApps #432 round 2, B1-1; brief correction 1): MediaExtractor opens the file and
 * finds at least one track with a duration above zero. Together with a FINALISED finish line (mux=ok) it is the only file the
 * coordinator publishes and then deletes from staging. Never throws; anything it cannot read is not playable.
 */
object PlayableFile {
    /** Test hook. */
    @Volatile internal var checkForTest: ((File) -> Boolean)? = null

    fun check(file: File): Boolean {
        checkForTest?.let { return it(file) }
        return runCatching {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(file.path)
                ex.trackCount >= 1 && (0 until ex.trackCount).any { i ->
                    val f = ex.getTrackFormat(i)
                    f.containsKey(MediaFormat.KEY_DURATION) && f.getLong(MediaFormat.KEY_DURATION) > 0L
                }
            } finally {
                runCatching { ex.release() }
            }
        }.getOrDefault(false)
    }
}
