/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A waiting file with no readable note is recovered, never left for ever (G16 §2.3, N2-046 second half; T1 rows 7-9). Runs only
 * inside the waiting publisher's worker, so its note writes are durable. Nothing here deletes audio.
 */
object WaitingRecovery {

    /** Written by a recovered note: the start is the file's mtime, never a recording start (H-9). */
    const val KEY_STARTED_FROM = "started_from"
    const val STARTED_FROM_MTIME = "mtime"

    /** Written by [WaitingRecordings.adopt] into the staging note before the move: the waiting file it moves to (row 8's link). */
    const val KEY_MOVED_TO = "movedTo"

    /** Written into the waiting note by [WaitingRecordings.adopt]: the staging path it came from. */
    const val KEY_FROM = "from"

    enum class Source(val tag: String) : com.baba.callvault.utils.safelog.LogKeyed {
        TMP("tmp"), STAGING("staging"), FILE("file");

        override val logKey: String get() = tag
    }

    data class Recovered(val name: String, val source: Source, val format: String)

    /** The note temp a kill left beside [recording] (`….tmp.note.tmp`), decoded; null when there is none or it does not decode. */
    fun tmpNote(recording: File): WaitingNote? {
        val tmp = File(StagingNote.fileFor(recording).path + StagingNote.TMP_SUFFIX)
        return tmp.takeIf { it.isFile }?.let { runCatching { WaitingNote.decode(it.readText()) }.getOrNull() }
    }

    /**
     * Row 8: the staging note [WaitingRecordings.adopt] left behind when it could not write the waiting note. Linked by its
     * `movedTo=` key (exact). A note without that key (written before 2.5.2's adopt) is used only when it is the ONE orphaned
     * staging note started before this file's last write and this is the ONE noteless waiting file (checklist 12).
     */
    fun orphanStagingNote(recording: File, stagingDir: File?, notelessWaiting: List<File>): Pair<File, StagingNote>? {
        val orphans = stagingDir?.listFiles().orEmpty()
            .filter { it.name.endsWith(StagingNote.SUFFIX) && !java.nio.file.Files.exists(File(it.parentFile, it.name.removeSuffix(StagingNote.SUFFIX)).toPath()) }
            .mapNotNull { f -> runCatching { f.readText() }.getOrNull()?.let { text -> StagingNote.decode(text)?.let { Triple(f, it, StagingNote.fields(text)) } } }
        orphans.firstOrNull { it.third[KEY_MOVED_TO] == recording.name }?.let { return it.first to it.second }
        val unlinked = orphans.filter { it.third[KEY_MOVED_TO] == null && it.second.startedAtMillis <= recording.lastModified() }
        if (unlinked.size != 1 || notelessWaiting.size != 1 || notelessWaiting[0].absolutePath != recording.absolutePath) return null
        return unlinked[0].first to unlinked[0].second
    }

    /** What the file's first bytes say it is: `ogg`, `mp4`, or `unknown`. */
    fun format(recording: File): String = runCatching {
        val head = ByteArray(12)
        val n = RandomAccessFile(recording, "r").use { it.read(head) }
        when {
            n >= 4 && head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() && head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte() -> "ogg"
            n >= 8 && head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() && head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte() -> "mp4"
            else -> "unknown"
        }
    }.getOrDefault("unknown")

    /** Row 9's note: `CallVault_recovered_<stamp>.<ext>` from the mtime in [zone], the type by magic, `started_from=mtime`. */
    fun synthesize(recording: File, zone: ZoneId, taken: (String) -> Boolean): Pair<StagingNote, String> {
        val fmt = format(recording)
        val (ext, mime) = when (fmt) {
            "ogg" -> "ogg" to "audio/ogg"
            "mp4" -> "m4a" to "audio/mp4"
            else -> "bin" to "application/octet-stream" // G02-E's queue keeps it (D7); never deleted
        }
        val mtime = recording.lastModified()
        val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss").withZone(zone).format(Instant.ofEpochMilli(mtime))
        val name = WaitingPublisher.freeName("$RECOVERED_PREFIX$stamp.$ext", taken)
        return StagingNote("none", name, mime, mtime, extra = mapOf(KEY_STARTED_FROM to STARTED_FROM_MTIME)) to fmt
    }

    const val RECOVERED_PREFIX = "CallVault_recovered_"

    /**
     * Writes the recovered note for [decision] durably (a worker). Returns what was recovered, or null when nothing usable was
     * found or the write failed (the caller then LEAVEs it, row 10). The staging note of row 8 is deleted only after the write.
     */
    fun recover(
        recording: File, decision: WaitingPolicy.Publish, otherNames: Set<String>, stagingDir: File?, notelessWaiting: List<File>,
        zone: ZoneId,
    ): Recovered? {
        val taken: (String) -> Boolean = { it in otherNames }
        return when (decision) {
            WaitingPolicy.Publish.RECOVER_FROM_TMP -> {
                val tmp = tmpNote(recording) ?: return null
                val note = tmp.copy(note = tmp.note.copy(fileName = WaitingPublisher.freeName(tmp.note.fileName, taken)))
                if (!write(recording, note.encode())) return null
                Recovered(note.note.fileName, Source.TMP, format(recording))
            }
            WaitingPolicy.Publish.RECOVER_FROM_STAGING_NOTE -> {
                val (noteFile, staging) = orphanStagingNote(recording, stagingDir, notelessWaiting) ?: return null
                val name = WaitingPublisher.freeName(staging.fileName, taken)
                val note = WaitingNote(staging.copy(fileName = name, extra = staging.extra - KEY_MOVED_TO), null)
                if (!write(recording, note.encode())) return null
                runCatching { noteFile.delete() }
                Recovered(name, Source.STAGING, format(recording))
            }
            WaitingPolicy.Publish.RECOVER_FROM_FILE -> {
                val (note, fmt) = synthesize(recording, zone, taken)
                if (!write(recording, WaitingNote(note, null).encode())) return null
                Recovered(note.fileName, Source.FILE, fmt)
            }
            else -> null
        }
    }

    /** Only writes when there is still no readable note: a writer that got there first wins. */
    private fun write(recording: File, text: String): Boolean =
        WaitingNoteStore.update(recording, durable = true) { current -> if (current?.let { WaitingNote.decode(it) } != null) null else text }
}
