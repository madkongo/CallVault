/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.net.Uri
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.transcription.PassCheckpoint
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * The temporary copy of a call that is only in Drive (G10 §7.5, #216, M13): a tap on it downloads the call here, transcribes
 * the copy and removes it. Nothing else reads or writes this folder, and nothing here can reach a recording the user keeps.
 *
 * Where: `cacheDir/transcribe-temp/<sha256(displayName)>/<token id>`. The name is hashed (no call name in a path) and the
 * file is named by the run's token, so two runs of one call never share a file and a prune can tell a live run's copy.
 *
 * The copy goes on every exit: [delete] in the run's `finally`, [deleteAllFor] with a recording's cascade, [pruneAll] at app start.
 * Every function is blocking file work: off the main thread only. The Drive read is a provider call that can hang, so it runs as a
 * [BoundedCall] with a cap; the copy also checks [download]'s `isInterrupted` between buffers, so a Stop is seen at the next buffer. A Stop while the provider gives no bytes needs the caller's thread interrupted (the join then ends and closes the stream).
 */
object DriveTempCopy {

    /** Why no copy was made. A closed list: logged as a code, never as text. */
    enum class Failure { NO_SPACE, COULD_NOT_READ, EMPTY }

    sealed interface Outcome {
        /** The whole call is at [file] ([bytes] long). The caller removes it. */
        data class Ready(val file: File, val bytes: Long) : Outcome

        /** No copy exists: nothing was left behind. */
        data class NotReady(val failure: Failure) : Outcome

        /** A Stop arrived while copying: the stream is closed and nothing was left behind. */
        data object Interrupted : Outcome
    }

    private const val TAG = "CV:DriveTempCopy"
    private const val DIR = "transcribe-temp"
    private const val BUFFER_BYTES = 4096

    /** Free space needed is this many times the call's size (a copy, plus the decoder's working room). */
    private const val FREE_SPACE_FACTOR = 2L

    /** The longest one download may take, a stalled or crawling provider included (a long call over a slow link is minutes, not an hour). */
    private const val DOWNLOAD_CAP_MS = 30L * 60 * 1000

    /** Free space needed when Drive gave no size (an unconfirmed size is 0): 100 MB covers a long call. */
    private const val UNKNOWN_SIZE_FLOOR_BYTES = 100L * 1024 * 1024

    fun root(context: Context): File = File(context.applicationContext.cacheDir, DIR)

    private fun dirFor(context: Context, name: String): File = File(root(context), PassCheckpoint.sha256(name))

    /** The one file a run of [name] under token [tokenId] downloads to. Not created. */
    fun fileFor(context: Context, name: String, tokenId: Long): File = File(dirFor(context, name), tokenId.toString())

    /**
     * Downloads [driveUri] to [dest] (from [fileFor]). Refused before the first byte when [freeBytes] is under twice
     * [expectedSizeBytes]. A failure, an empty file, a stop or a provider that stops answering removes [dest] again: the result is a
     * whole copy or nothing. The provider read is a [BoundedCall] (checklist 8): at most [capMs] in all, then the stream is closed
     * and the read given up. [open] and [freeBytes] are test seams: the provider and the phone's free space.
     */
    fun download(
        context: Context,
        driveUri: Uri,
        dest: File,
        expectedSizeBytes: Long,
        isInterrupted: () -> Boolean,
        freeBytes: () -> Long = { dest.parentFile?.also { it.mkdirs() }?.usableSpace ?: 0L },
        capMs: Long = DOWNLOAD_CAP_MS,
        open: () -> InputStream? = { context.contentResolver.openInputStream(driveUri) },
    ): Outcome {
        val needed = if (expectedSizeBytes > 0L) expectedSizeBytes * FREE_SPACE_FACTOR else UNKNOWN_SIZE_FLOOR_BYTES
        if (freeBytes() < needed) return Outcome.NotReady(Failure.NO_SPACE)
        val result = BoundedCall.runWithResource(
            BoundedName.DRIVE_COPY,
            capMs,
            log = { CallEndLog.record(context, it) },
            // One call per name: each run has its own slot (its token's file name), so two taps never block each other.
            slot = dest.name,
            open = { open() ?: throw IOException("the provider gave no stream") },
            use = { input -> copy(input, dest, isInterrupted) },
        )
        val outcome = when (result) {
            is BoundedResult.Done -> if (result.value > 0L) Outcome.Ready(dest, result.value) else Outcome.NotReady(Failure.EMPTY)
            BoundedResult.NoValue -> Outcome.Interrupted
            // A stop that woke the wait (the caller's thread was interrupted) is a stop, not a provider that failed.
            else -> if (isInterrupted()) Outcome.Interrupted else Outcome.NotReady(Failure.COULD_NOT_READ)
            // Threw (told by the call itself), TimedOut (told: hung) and Busy otherwise: no whole copy exists.
        }
        if (outcome !is Outcome.Ready) {
            discard(context, dest)
            // The folder the free-space check made, when nothing else is in it.
            dropIfEmpty(dest.parentFile)
        }
        return outcome
    }

    /** Bytes written, or null when [isInterrupted] said stop. Runs on the bounded call's thread. */
    private fun copy(input: InputStream, dest: File, isInterrupted: () -> Boolean): Long? {
        dest.parentFile?.mkdirs()
        val buffer = ByteArray(BUFFER_BYTES)
        var total = 0L
        dest.outputStream().use { out ->
            while (true) {
                if (isInterrupted()) return null
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                total += n
            }
        }
        return total
    }

    /**
     * Pulls [driveUri] into [dest] for the merge (the code `MergeService` had, moved here unchanged): true when a non-empty copy was
     * written, false for none (an empty file is removed). Throws on a read or write failure, as the merge's own `runCatching` expects.
     */
    fun fetch(context: Context, driveUri: Uri, dest: File, open: () -> InputStream? = { context.contentResolver.openInputStream(driveUri) }): Boolean {
        open()?.use { input -> dest.outputStream().use { output -> input.copyTo(output) } } ?: return false
        if (dest.length() <= 0L) {
            discard(context, dest)
            return false
        }
        return true
    }

    /** Removes one run's copy and its folder when that is now empty. Never throws; a copy that stays is told. */
    fun delete(context: Context, name: String, tokenId: Long) {
        val file = fileFor(context, name, tokenId)
        discard(context, file)
        dropIfEmpty(file.parentFile)
    }

    /** Removes every copy of [names] (a deleted recording's whole folder). Returns how many folders went. */
    fun deleteAllFor(context: Context, names: Collection<String>): Int = names.count { name ->
        val dir = dirFor(context, name)
        val had = dir.listFiles() != null
        if (had && !runCatching { dir.deleteRecursively() }.getOrDefault(false)) tellNotRemoved(context)
        had
    }

    /**
     * The app-start prune (M13): every copy whose token is not in [liveTokenIds]. A fresh process has no live run, so all of it
     * goes; a run that started before this ran keeps its own. Returns how many files were removed.
     */
    fun pruneAll(context: Context, liveTokenIds: Set<Long>): Int {
        var removed = 0
        for (dir in root(context).listFiles().orEmpty()) {
            for (file in dir.listFiles().orEmpty()) {
                if (file.name.toLongOrNull() in liveTokenIds) continue
                if (discard(context, file)) removed++
            }
            dropIfEmpty(dir)
        }
        if (removed > 0) AppLogger.i(TAG, "Pruned $removed downloaded Drive cop${if (removed == 1) "y" else "ies"}")
        return removed
    }

    /**
     * Removes [file]: true when a file went, false when none was there or it could not be removed (the second is told). Files.deleteIfExists
     * and not File.delete(), which cannot tell "was not there" from "could not be removed".
     */
    private fun discard(context: Context, file: File): Boolean =
        runCatching { java.nio.file.Files.deleteIfExists(file.toPath()) }
            .onFailure { tellNotRemoved(context) }
            .getOrDefault(false)

    /** Removes [dir] when nothing is in it. A folder that stays is only an empty folder: the next prune takes it. */
    private fun dropIfEmpty(dir: File?) {
        if (dir == null) return
        runCatching { if (dir.listFiles()?.isEmpty() == true) java.nio.file.Files.deleteIfExists(dir.toPath()) }
    }

    private fun tellNotRemoved(context: Context) {
        CallEndLog.record(context, SafeLine.of(LibraryLines.RUN_DRIVE_COPY_NOT_REMOVED))
    }
}
