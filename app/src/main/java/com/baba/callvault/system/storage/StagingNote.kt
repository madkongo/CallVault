/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.io.File

/** What the app knows about how a recorder session that outlived the app ended; see [StagingNote.orphanStop]. */
enum class OrphanStop {
    NONE,

    /** The recorder confirmed it stopped this file; whether the call's end was inside it is not known. */
    STOPPED,

    /** As [STOPPED], and the stop came when the phone call ended: the file covers the call to its end. */
    CALL_ENDED,
}

/**
 * Where a staged recording was going, written beside it the moment it starts.
 *
 * A recording lives in private storage until the call ends and it is published. If the phone kills
 * CallVault mid-call, nothing publishes it — and without this note nobody knows its name, folder or type.
 * Plain `key=value` lines rather than JSON so it parses in unit tests and survives a half-written file:
 * anything incomplete decodes to null and is treated as "no note".
 */
data class StagingNote(
    val folderUri: String,
    val fileName: String,
    val mimeType: String,
    val startedAtMillis: Long,
    val orphanStop: OrphanStop = OrphanStop.NONE,
    /** Seconds the recording ran on after its call ended (only set past 30 s, by the orphan stop); 0 = not told. */
    val ranOnSeconds: Int = 0,
    /** The orphaned session was an app call (those never appear in the call log). */
    val appCall: Boolean = false,
    /**
     * `SystemClock.elapsedRealtime()` when the staged file was created, before any audio (G02-E §3c.3): the earliest start of the
     * elapsed length bound. Null in notes written before 2.5.2.
     */
    val startedElapsedMs: Long? = null,
    /** `Settings.Global.BOOT_COUNT` at that moment; -1 unreadable, null in older notes. Elapsed times compare only within one boot. */
    val bootCount: Int? = null,
    /**
     * Every key this class does not know, in order (G02-E §5d, G16 §6.3): another component's fields (a waiting note's, the repair's
     * crash-safety fields) survive every rewrite by a writer that only knows its own.
     */
    val extra: Map<String, String> = emptyMap(),
) {
    fun encode(): String = listOf(
        "v=1",
        "folder=$folderUri",
        "name=$fileName",
        "mime=$mimeType",
        "started=$startedAtMillis",
    ).plus(if (orphanStop == OrphanStop.NONE) emptyList() else listOf("orphan=${orphanStop.name}"))
        .plus(if (ranOnSeconds > 0) listOf("ranon=$ranOnSeconds") else emptyList())
        .plus(if (appCall) listOf("appcall=1") else emptyList())
        .plus(startedElapsedMs?.let { listOf("startedElapsed=$it") } ?: emptyList())
        .plus(bootCount?.let { listOf("boot=$it") } ?: emptyList())
        .plus(extra.map { (k, v) -> "$k=$v" }).joinToString("\n")

    companion object {
        /** Appended to the staged file's name: `rec_stage_123.tmp` → `rec_stage_123.tmp.note`. */
        const val SUFFIX = ".note"

        fun fileFor(staged: File): File = File(staged.parentFile, staged.name + SUFFIX)

        /** A note being written: `rec_stage_1.tmp.note` → `rec_stage_1.tmp.note.tmp`. Never a note, never a recording. */
        const val TMP_SUFFIX = ".tmp"

        fun isStrayNoteTemp(file: File): Boolean = file.name.endsWith(SUFFIX + TMP_SUFFIX)

        /** The keys this class reads; everything else in a note goes to [extra]. */
        private val KNOWN = setOf("v", "folder", "name", "mime", "started", "orphan", "ranon", "appcall", "startedElapsed", "boot")

        /** Test hook: replaces the final rename, to inject a crash between the temp write and the rename. */
        @Volatile internal var renameForTest: ((File, File) -> Boolean)? = null

        /** Test hook: counts fsyncs, so a test can prove the call-start path does none. */
        @Volatile internal var onSyncForTest: (() -> Unit)? = null

        /**
         * Writes [note] to [noteFile] through a temp file and a rename, so a kill mid-write leaves the old note (or none), never an
         * empty or half one. Returns false on failure; the temp is removed.
         *
         * [durable] adds an fsync before the rename (G02-E §5d, G16 §6.3), so a power loss cannot leave a renamed but empty note.
         * REQUIRED, no default (G16-A brief check): true only off the call path (the repair, the publish); false at call start, stop,
         * mic-heal and every in-call write, where nothing new may block (G16 review H2). Either way the rename keeps the write atomic.
         */
        fun writeAtomically(noteFile: File, text: String, durable: Boolean): Boolean {
            val tmp = File(noteFile.parentFile, noteFile.name + TMP_SUFFIX)
            val ok = runCatching {
                java.io.FileOutputStream(tmp).use { out ->
                    out.write(text.toByteArray())
                    if (durable) { onSyncForTest?.invoke(); out.fd.sync() }
                }
                (renameForTest ?: { a, b -> a.renameTo(b) })(tmp, noteFile)
            }
                .onFailure { com.baba.callvault.utils.AppLogger.w("CV:StagingNote", "Could not write ${noteFile.name}: ${it.message}") }
                .getOrDefault(false)
            if (!ok) runCatching { tmp.delete() }
            return ok
        }

        /**
         * Deletes a staged recording that was published or discarded, and its note with it (review N19: the note
         * was left behind until the next rescue sweep). Returns whether the recording is gone; the caller logs a false.
         * The recording goes first and the note only once it is gone: a recording that could not be deleted keeps its
         * note, so the rescue can still save it under its own name and folder.
         */
        fun deleteWithNote(staged: File): Boolean {
            staged.delete()
            if (staged.exists()) return false
            fileFor(staged).delete()
            WaitingNoteStore.forget(staged) // its per-note monitor goes with it (G16 round 2, Kotlin L5)
            // The AAC sample journal is a companion too (G02-E §2b L4): it goes with its recording, never on its own before it.
            File(staged.parentFile, staged.name + com.baba.callvault.media.journal.AacJournal.SUFFIX).delete()
            return true
        }

        /** A note's `key=value` lines, in order; a repeated key keeps its first value. */
        fun fields(text: String): LinkedHashMap<String, String> {
            val out = LinkedHashMap<String, String>()
            text.lineSequence().forEach { line ->
                val at = line.indexOf('=')
                if (at > 0) out.putIfAbsent(line.substring(0, at), line.substring(at + 1))
            }
            return out
        }

        fun decode(text: String): StagingNote? {
            val fields = fields(text)
            return StagingNote(
                folderUri = fields["folder"]?.takeIf { it.isNotBlank() } ?: return null,
                fileName = fields["name"]?.takeIf { it.isNotBlank() } ?: return null,
                mimeType = fields["mime"]?.takeIf { it.isNotBlank() } ?: return null,
                startedAtMillis = fields["started"]?.toLongOrNull() ?: return null,
                orphanStop = fields["orphan"]?.let { v -> OrphanStop.entries.firstOrNull { it.name == v } } ?: OrphanStop.NONE,
                ranOnSeconds = fields["ranon"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                appCall = fields["appcall"] == "1",
                startedElapsedMs = fields["startedElapsed"]?.toLongOrNull(),
                bootCount = fields["boot"]?.toIntOrNull(),
                extra = fields.filterKeys { it !in KNOWN },
            )
        }

        /**
         * True only when the note beside [staged] is readable and carries an orphan-stop mark: the orphan check or the stuck-mic heal
         * stopped that session and handed the file to the cut-off rescue, which publishes it (#403). Unreadable or absent is false
         * (the engine's own publish then runs as it always did).
         */
        fun isRescueOwned(staged: File): Boolean {
            val note = fileFor(staged).takeIf { it.exists() } ?: return false
            return runCatching { decode(note.readText()) }.getOrNull()?.let { it.orphanStop != OrphanStop.NONE } == true
        }

        /**
         * Writes [stop] into the note beside [staged]. Returns false when there is no readable note (nothing is written).
         * The mark travels with the file, whichever worker publishes it, even after it moved into waiting storage.
         */
        fun markOrphanStop(staged: File, stop: OrphanStop, ranOnSeconds: Int = 0, appCall: Boolean = false, durable: Boolean): Boolean =
            // Under the note's lock (G16 §2.2); the mic-heal and start callers pass durable = false, and the fsync follows on NoteSync.
            WaitingNoteStore.update(staged, durable) { text ->
                text?.let { runCatching { decode(it) }.getOrNull() }?.copy(orphanStop = stop, ranOnSeconds = ranOnSeconds, appCall = appCall)?.encode()
            }

        /**
         * Replaces the file name in the note beside [staged], keeping every other field (review N16: an app call's
         * direction and late app/caller are learned after the note is written; a rescue after a kill would
         * publish the start-time name). Writes only when the staged file and a readable note both exist, so a
         * recording that finished meanwhile never gets a stray note back. Returns whether it wrote.
         */
        fun updateFileName(staged: File, fileName: String, durable: Boolean): Boolean {
            if (fileName.isBlank() || !staged.exists()) return false
            var same = false
            // Under the note's lock (G16 §2.2); the in-call lookup passes durable = false, and the fsync follows on NoteSync.
            val written = WaitingNoteStore.update(staged, durable) { text ->
                val note = text?.let { runCatching { decode(it) }.getOrNull() } ?: return@update null
                if (note.fileName == fileName) { same = true; null } else note.copy(fileName = fileName).encode()
            }
            return written || same
        }
    }
}
