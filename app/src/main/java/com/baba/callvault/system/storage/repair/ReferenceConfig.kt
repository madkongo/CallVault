/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines
import java.util.concurrent.ConcurrentHashMap
import com.baba.callvault.integrations.adb.BoundedName

/**
 * The reference-file config of a parser repair (G02-E §3c.2; untrunc's idea): the AAC config (rate, channels, csd-0) of the user's
 * NEWEST finished CallVault `.m4a` with the same channel count, read with MediaExtractor. [CutOffRepair] uses it only when its rate is
 * the one the length test decided; a reference at another rate is rejected there. It is looked up lazily, once per channel count
 * per run, only when the parser path asks; a failed or slow read is no reference (the candidate config is used), never a guess.
 */
class ReferenceConfig internal constructor(private val read: (Int) -> CutOffRepair.Config?) {
    private val cache = ConcurrentHashMap<Int, Holder>()
    private class Holder(val config: CutOffRepair.Config?)

    fun forChannels(channels: Int): CutOffRepair.Config? = cache.getOrPut(channels) { Holder(read(channels)) }.config

    companion object {
        private const val TAG = "CV:RepairReference"
        /** How many of the newest recordings are opened at most to find one with the wanted channel count. */
        const val MAX_READS = 5
        const val READ_CAP_MS = 5_000L

        /**
         * The candidate rows, newest first: a played (`durationSeconds` known) `.m4a` on this device that is neither a repaired copy
         * nor a saved raw. Pure.
         */
        fun candidates(rows: List<RecordingEntry>): List<RecordingEntry> = rows
            .filter { it.durationSeconds != null && it.displayName.endsWith(".m4a", ignoreCase = true) && RepairScan.isLocal(it.localUri) }
            .filterNot { RepairScan.excluded(it.displayName, emptySet(), emptySet(), emptySet()) }
            .sortedByDescending { it.lastModified }

        /** The first of at most [MAX_READS] [candidates] whose config has [channels]; a read that fails is skipped. Pure. */
        fun pick(rows: List<RecordingEntry>, channels: Int, read: (RecordingEntry) -> CutOffRepair.Config?): CutOffRepair.Config? =
            candidates(rows).take(MAX_READS).firstNotNullOfOrNull { row -> runCatching { read(row) }.getOrNull()?.takeIf { it.channels == channels } }

        /**
         * For one repair run: the catalog is read once here (no runBlocking, threading policy); the files are opened only if the parser
         * path asks. An unreadable catalog is no reference.
         */
        suspend fun forRun(context: Context): ReferenceConfig {
            val rows = RecordingCatalog.allOrNull(context)
            return ReferenceConfig { channels ->
                if (rows == null) null else pick(rows, channels) { row -> readConfig(context, row.localUri ?: return@pick null) }
            }
        }

        /** The AAC track's config of the file at [uri], within [READ_CAP_MS]; null on any failure. */
        private fun readConfig(context: Context, uri: String): CutOffRepair.Config? {
            val r = BoundedCall.run(BoundedName.REPAIR_REFERENCE, READ_CAP_MS, { AppLogger.w(TAG, it.render()) }) {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(context, Uri.parse(uri), null)
                    (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull { it.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC }
                        ?.let { f ->
                            val csd = f.getByteBuffer("csd-0") ?: return@let null
                            val bytes = ByteArray(csd.remaining()).also { csd.duplicate().get(it) }
                            CutOffRepair.Config(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), bytes)
                        }
                } finally {
                    runCatching { ex.release() }
                }
            }
            return (r as? BoundedResult.Done)?.value
        }
    }
}
