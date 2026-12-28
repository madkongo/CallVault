/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The recorder's summary of the time a direct capture lost and what became of it (BabApps #569, #571), as one capture-health line. Written only
 * when something happened; numbers and fixed words only. It is its own line (the `readErrors=` line is matched whole by the app).
 *
 * `direct gaps: reopens=<n> probes=<n> deadMs=<ms> filledMs=<ms> dropFilledMs=<ms> zeroDropped=<n> splicedMs=<ms> unrecoveredMs=<ms> incidentsNotKeyed=<n> spans=<startMs>+<lengthMs>,...`
 *
 * - `deadMs`: time the record was down while a call was up (filled as silence as it accrued).
 * - `filledMs`: all silence written to the file; `dropFilledMs`: the part of it that stood in for audio the encoder never got (a full queue, a chunk the codec refused).
 * - `splicedMs`: owed silence NOT written (a wedged codec, or the stop budget ran out). `unrecoveredMs`: a death never recovered, death to the end.
 * - `spans`: where the silences are on the file's own clock (at most [MAX_SPANS]; `-` when none).
 */
internal object DirectGapsLine {
    const val PREFIX = "direct gaps:"
    const val MAX_SPANS = 8

    private fun ms(frames: Long) = frames * 1000L / DirectCaptureConfig.SAMPLE_RATE

    /** The line, or null when nothing was lost, reopened or filled. */
    fun build(read: ReadGapStats?, enc: GapStats?, queueDropFrames: Long): String? {
        val r = read ?: ReadGapStats(0, 0, 0L, 0L, 0)
        val e = enc ?: GapStats.NONE
        val happened = r.any || e.filledUnseenFrames > 0L || e.filledDroppedFrames > 0L || e.zeroPiecesDropped > 0L || e.splicedFrames > 0L || queueDropFrames > 0L
        if (!happened) return null
        val filledMs = ms(e.filledUnseenFrames + e.filledDroppedFrames)
        val dropFilledMs = ms(minOf(queueDropFrames, e.filledUnseenFrames) + e.filledDroppedFrames)
        val spans = e.spans.take(MAX_SPANS).joinToString(",") { "${it.startMs}+${it.lengthMs}" }.ifEmpty { "-" }
        return "$PREFIX reopens=${r.reopens} probes=${r.probes} deadMs=${ms(r.deadFrames)} filledMs=$filledMs dropFilledMs=$dropFilledMs " +
            "zeroDropped=${e.zeroPiecesDropped} splicedMs=${ms(e.splicedFrames)} unrecoveredMs=${r.unrecoveredMs} incidentsNotKeyed=${r.incidentsNotKeyed} spans=$spans"
    }
}
