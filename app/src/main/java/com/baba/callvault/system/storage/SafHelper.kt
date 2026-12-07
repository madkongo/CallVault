/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines
import com.baba.callvault.utils.safelog.templates.RescueLines
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract

/**
 * SafHelper provides utility functions for working with the Android Storage Access Framework (SAF).
 *
 * Users explicitly grant access to a folder via the system document-tree picker.
 */
object SafHelper {

    private const val TAG = "CV:SafHelper"

    /** Prefix for the app-private staging temp files used when a provider rejects `"rw"`. */
    private const val STAGING_TEMP_PREFIX = "rec_stage_"

    /** Staged output that is not a call (a merge): [CutOffRescueWorker] must never publish it. */
    private const val NON_RECOVERABLE_TEMP_PREFIX = "merge_stage_"
    private const val STAGING_TEMP_SUFFIX = ".tmp"

    /** Sub-directory of `filesDir` holding recordings that are still being made. */
    private const val STAGING_DIR_NAME = "staging"

    /**
     * Holds the result of a successful [createAudioFile] call.
     *
     * @param uri         The destination document, or **null until the recording is published**. A
     *                    recording in progress deliberately has no file in the user's folder — see
     *                    [createAudioFile] — so anything that needs a URI must wait for
     *                    [publishStagedRecording].
     * @param descriptor  An open read-write [ParcelFileDescriptor] the muxer writes into: always the
     *                    seekable staging file. Must be closed after use.
     * @param displayName A human-readable path for logging (e.g. "Recordings/call_incoming_….webm").
     * @param stagingFile Where the recording is being written. The caller publishes it with
     *                    [publishStagedRecording] once the container is finalised.
     * @param folderUri   The chosen folder, carried so the destination can be created at the end.
     * @param fileName    The name the published file will take.
     * @param mimeType    The MIME type the published file will take.
     * @param waiting     The folder was not usable, so the recording is kept in CallVault's own storage
     *                    ([WaitingRecordings]) and [folderUri] is null: it is saved into a folder later (review N5).
     */
    data class SafResult(
        val uri: Uri?,
        val descriptor: ParcelFileDescriptor,
        val displayName: String,
        val stagingFile: File? = null,
        val folderUri: Uri? = null,
        val fileName: String? = null,
        val mimeType: String? = null,
        val waiting: Boolean = false,
        /**
         * The AAC sample journal (G02-E §2b), append-only, preamble written; null for Opus, a merge, or when it could not be made (the
         * recording goes on without it). Whoever starts the writer passes it on and closes this copy.
         */
        val journalFd: ParcelFileDescriptor? = null,
    )

    /** The note beside a staged file: where it is going and when it began, so a rescue (or a stuck-mic hand-over) can name and mark it. */
    internal fun writeStagingNote(
        tempFile: File, folderUri: String, fileName: String, mimeType: String, nowMs: Long = System.currentTimeMillis(),
        startedElapsedMs: Long? = null, bootCount: Int? = null,
    ): Boolean =
        StagingNote.writeAtomically(
            StagingNote.fileFor(tempFile),
            StagingNote(folderUri, fileName, mimeType, nowMs, startedElapsedMs = startedElapsedMs, bootCount = bootCount).encode(),
            durable = false, // the call-start path: no fsync (G16 review H2)
        )

    /**
     * Creates a new audio file inside the user-chosen SAF folder and returns a **seekable read-write**
     * descriptor for [MediaMuxer][android.media.MediaMuxer] to write into (it seeks back to patch the
     * container index on finalize, so a write-only fd is not enough).
     *
     * Most providers hand out a `"rw"` fd for a freshly created file. Some — Downloads, SD-card, and
     * cloud/synced or certain OEM document providers — reject it with `FileNotFoundException:
     * "Unsupported mode: rw"`. For those we transparently **stage** the recording to an app-private temp
     * file (internal storage always gives a real seekable rw fd) and return it via [SafResult.stagingFile];
     * the caller copies it into the SAF file write-only at finalize (the same path [copyFileToFolder]
     * proves works on every provider). This never throws for the mode issue — it returns null only if the
     * folder/file truly cannot be created.
     *
     * @param context    App context used to resolve the [DocumentFile] and open the FD.
     * @param folderUri  The tree URI of the destination folder (from the document-tree picker).
     * @param fileName   The desired file name including extension (e.g. "call_incoming_….webm").
     * @param mimeType   The MIME type of the file (e.g. "audio/webm" for Opus, "audio/mp4" for AAC).
     * @return A [SafResult] with the URI, open FD, display name, and optional staging file; or null on failure.
     */
    fun createAudioFile(
        context: Context,
        folderUri: Uri,
        fileName: String,
        mimeType: String,
        recoverable: Boolean = true,
    ): SafResult? {
        val directory = DocumentFile.fromTreeUri(context, folderUri) ?: return null
        // Checked here rather than discovered at finalize: a folder the user has revoked or unmounted
        // must fail the recording immediately, while there is still someone to tell.
        if (!directory.canWrite()) return null

        // ALWAYS staged, and the destination file is NOT created yet. Both halves matter:
        //
        //  - Muxing straight into the SAF file meant the user's folder held a **growing** file for the
        //    whole call. Syncthing, FolderSync and Nextcloud upload what they find, so they captured
        //    truncated recordings; upstream diagnosed exactly this.
        //  - Creating the file up front and filling it at finalize is no better on its own: the folder
        //    then holds a **0-byte** file for the whole call, and a sync tool that uploads once takes
        //    the empty one.
        //
        // So nothing appears in the user's folder until there is a complete recording to put there.
        // The cost is one extra copy of a few megabytes, which is nothing beside losing the call.
        val prefix = if (recoverable) STAGING_TEMP_PREFIX else NON_RECOVERABLE_TEMP_PREFIX
        val tempFile = runCatching { File.createTempFile(prefix, STAGING_TEMP_SUFFIX, stagingDir(context)) }
            .getOrElse { e -> AppLogger.e(TAG, "Failed to create staging temp file", e); return null }
        // Where this recording is going, beside it, so a call cut off by the app being killed can still be
        // saved under its own name (CutOffRescueWorker). Best effort: without it the rescue uses a generic name.
        var journalElapsed = com.baba.callvault.system.storage.repair.CaptureClock.elapsedMs()
        if (recoverable) {
            // The elapsed start and boot (G02-E §3c.3): taken here, before any audio, so it is the earliest possible start.
            val elapsed = journalElapsed
            val boot = com.baba.callvault.system.storage.repair.CaptureClock.cachedBootCount()
            runCatching { check(writeStagingNote(tempFile, folderUri.toString(), fileName, mimeType, startedElapsedMs = elapsed, bootCount = boot)) { "write failed" } }
                .onFailure { AppLogger.w(TAG, "Could not write the staging note for ${tempFile.name}: ${it.message}") }
            // Its fsync after capture start, on NoteSync's thread: nothing here waits on a disk flush (G16 H2).
            NoteSync.later(StagingNote.fileFor(tempFile), NoteSync.START_DELAY_MS)
        }
        val tempFd = runCatching {
            ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE)
        }.getOrElse { e ->
            AppLogger.e(TAG, "Failed to open staging temp fd", e)
            runCatching { tempFile.delete() }
            return null
        }
        AppLogger.i(TAG, "Staging recording to ${tempFile.name} → will publish into $folderUri at finalize")
        val journalFd = if (recoverable) com.baba.callvault.media.journal.JournalFiles.open(context, tempFile, mimeType, elapsed = journalElapsed) else null
        return SafResult(
            uri = null,
            descriptor = tempFd,
            displayName = "${directory.name}/$fileName",
            stagingFile = tempFile,
            folderUri = folderUri,
            fileName = fileName,
            mimeType = mimeType,
            journalFd = journalFd,
        )
    }

    /**
     * Where a recording lives while it is being made.
     *
     * `filesDir`, deliberately, **not** `cacheDir`. Android is free to delete a cache directory when
     * storage runs low, and doing that to a call in progress would destroy the recording — the one
     * failure this whole staging arrangement exists to prevent. A directory the system will not touch
     * costs nothing extra, and the file is deleted as soon as it has been published.
     */
    private fun stagingDir(context: Context): File =
        File(context.filesDir, STAGING_DIR_NAME).apply { mkdirs() }

    /** The staging directory if it exists, without creating it. */
    fun stagingDirOrNull(context: Context): File? =
        File(context.filesDir, STAGING_DIR_NAME).takeIf { it.isDirectory }

    /** A merge's staged file: never published by the rescue, always a copy of parts still in the library (C4). */
    fun isMergeStaging(file: File): Boolean =
        file.isFile && file.name.startsWith(NON_RECOVERABLE_TEMP_PREFIX) && file.name.endsWith(STAGING_TEMP_SUFFIX)

    /** A call recording's staged file (not a merge, not a note). */
    fun isStagedRecording(file: File): Boolean =
        file.isFile && file.name.startsWith(STAGING_TEMP_PREFIX) && file.name.endsWith(STAGING_TEMP_SUFFIX) &&
            !StagingNote.isStrayNoteTemp(file)

    /**
     * Creates the destination file and writes [srcFile] into it, once there is a finished recording.
     *
     * Deliberately the *last* step. Until this runs, the user's folder contains nothing at all for this
     * call — which is what makes a half-uploaded or empty recording impossible rather than unlikely.
     *
     * Since G16 §2.4 (#346) the bytes go into a hidden `.<base>.cvpart.<ext>` with the real mime first and are renamed once
     * complete ([SafPublish], [StagedPublish]); every caller says who it is ([caller], for the staging register) and whether its
     * path may fsync inline ([durable]: workers only). A first attempt never adopts an existing document; only a [resume] token
     * may, on size and content key. Returns only the URI: the callers keep the name and mime they asked for, as before (a provider
     * that numbers a clash renames the document, and the engine/VRC catalogue under their asked name exactly as they did with the
     * direct create; the waiting publisher, which needs the provider's name, calls [SafPublish.publish] for its [StagedPublish.Result]).
     *
     * @return the new document's URI, or null if the file could not be created or written. On failure
     *   the caller keeps the staged file rather than deleting it: an unpublished recording on internal
     *   storage is recoverable, and a deleted one is not.
     */
    fun publishStagedRecording(
        context: Context,
        folderUri: Uri,
        fileName: String,
        mimeType: String,
        srcFile: File,
        caller: StagingRegister.Caller,
        durable: Boolean,
        resume: PublishToken? = null,
        mergeInputs: List<String> = emptyList(),
        onCreated: (PublishToken) -> Unit = {},
        onRenamed: (PublishToken) -> Unit = {},
        /** The rescue and the waiting publisher stop for a call; a call-end publish never does (round 2). */
        shouldStop: () -> Boolean = { false },
        keyFailures: Int = 0,
        onKeyUnknown: () -> Unit = {},
    ): Uri? = SafPublish.publish(
        context, folderUri, fileName, mimeType, srcFile, caller, durable, resume, mergeInputs, onCreated, onRenamed, shouldStop,
        keyFailures = keyFailures, onKeyUnknown = onKeyUnknown,
    )
        ?.let { Uri.parse(it.uri) }
        .also { if (it == null) AppLogger.e(TAG, "Could not publish a staged recording into the folder; the private copy is kept") }

    /**
     * Streams a finished staged recording ([srcFile]) into the already-created SAF file at [destUri]
     * using a WRITE-ONLY stream — which works on the providers that reject `"rw"` (see [copyFileToFolder]).
     * Called at finalize when [createAudioFile] returned a [SafResult.stagingFile].
     *
     * @return true if the bytes were fully written; false on any failure (temp is then kept for recovery).
     */
    fun writeStagedFileToUri(context: Context, srcFile: File, destUri: Uri): Boolean = runCatching {
        context.contentResolver.openOutputStream(destUri, "wt")?.use { output ->
            srcFile.inputStream().use { input -> input.copyTo(output) }
        } ?: run {
            AppLogger.e(TAG, "openOutputStream returned null for $destUri")
            return false
        }
        true
    }.getOrElse { e ->
        AppLogger.e(TAG, "Failed to write staged recording into $destUri", e)
        false
    }

    /**
     * Returns true if [folderUri] points to an existing, writable SAF folder.
     * Used to validate the user's chosen recording folder before starting a session.
     *
     * @param context   App context used to resolve the [DocumentFile].
     * @param folderUri The tree URI to validate, or null.
     * @return true if the folder exists and is writable; false if null or inaccessible.
     */
    /**
     * SAF document-provider authorities that are cloud/synced and therefore unreliable as the LIVE
     * recording-capture folder: they reject `"rw"` and report file length asynchronously (0 right after
     * a write), which breaks in-progress capture and the empty-recording guard. They are perfectly fine
     * as the Drive *backup* target (that copy happens after the recording is finalised).
     */
    private val CLOUD_PROVIDER_AUTHORITIES = setOf(
        "com.google.android.apps.docs.storage",                          // Google Drive
        "com.google.android.apps.docs.storage.legacy",                   // Google Drive (legacy)
        "com.microsoft.skydrive.content.StorageAccessProvider",          // OneDrive
        "com.dropbox.product.android.dbapp.document_provider.documents", // Dropbox
    )

    /**
     * Returns true if [uri] is served by a known cloud/sync document provider (Google Drive, OneDrive,
     * Dropbox). Used to reject such folders as the capture destination and to warn about an existing one.
     */
    fun isCloudFolder(uri: Uri?): Boolean =
        uri?.authority?.let { it in CLOUD_PROVIDER_AUTHORITIES } == true

    @OptIn(ExperimentalContracts::class)
    fun isFolderValid(context: Context, folderUri: Uri?): Boolean {
        // Tells the compiler: if we returns true, folderUri is not null. Prevent false compiler error and warnings.
        contract {
            returns(true) implies (folderUri != null)
        }
        if (folderUri == null) return false
        val directory = DocumentFile.fromTreeUri(context, folderUri)
        return directory != null && directory.exists() && directory.canWrite()
    }

    /**
     * Returns a human-readable display name for a SAF folder URI.
     * Used in the Settings screen to show which folder recordings are saved to.
     *
     * @param context   App context used to resolve the [DocumentFile].
     * @param folderUri The tree URI, or null.
     * @return The folder name (e.g. "Recordings"), or null.
     */
    fun getFolderDisplayNameOrNull(context: Context, folderUri: Uri?): String? {
        if (folderUri == null) return null
        val directory = DocumentFile.fromTreeUri(context, folderUri)
        return directory?.name
    }

    /** Outcome of [copyFileToFolder] — an upload that was skipped is as good as one that ran. */
    sealed interface CopyResult {
        /** The recording was already in the destination folder; nothing was uploaded. */
        data class AlreadyPresent(val uri: Uri) : CopyResult

        /** The bytes were streamed and published under the final name. */
        data class Copied(val uri: Uri, val bytes: Long) : CopyResult

        /** Nothing usable landed in the destination; [reason] is safe to log (no file content). */
        data class Failed(val reason: String) : CopyResult
    }

    /**
     * Copies [srcUri] into [destFolderUri] as [displayName], **idempotently and atomically**.
     *
     * - *Idempotent*: a copy that is already there (same name, same size) is reported as
     *   [CopyResult.AlreadyPresent] instead of being uploaded a second time. Repeating the call — which
     *   is exactly what a WorkManager retry does — therefore costs nothing and produces no twin.
     * - *Atomic*: the bytes are streamed into a staging document ([CloudCopyPolicy.stagingNameFor]) and
     *   only renamed to [displayName] once the stream finished. An attempt killed mid-copy (the OEM
     *   background killer does this to large uploads) can then never leave something that *looks* like a
     *   finished recording; the next attempt cleans the leftover up and starts over.
     *
     * Uses a WRITE-ONLY output stream throughout, which is what works on cloud providers like Google
     * Drive (they reject "rw").
     *
     * @param context       App context used for content resolver operations.
     * @param srcUri        The content URI of the source file to copy.
     * @param destFolderUri The tree URI of the destination folder.
     * @param displayName   The desired file name for the copy (including extension).
     * @param mimeType      The MIME type of the file (e.g. "audio/ogg").
     * @param sourceSize    Byte length of the source, used to recognise a truncated earlier attempt.
     *                      Pass a non-positive value when it is unknown (nothing is then replaced).
     */
    fun copyFileToFolder(
        context: Context,
        srcUri: Uri,
        destFolderUri: Uri,
        displayName: String,
        mimeType: String,
        sourceSize: Long,
        timings: CopyTimings = CopyTimings(),
        known: KnownDest? = null,
    ): CopyResult {
        val dir = timings.time("resolve") { DocumentFile.fromTreeUri(context, destFolderUri) }
            ?: return CopyResult.Failed("destination folder could not be resolved")
        // A caller that has just listed the folder (the sweep) has already proved it writable.
        if (known == null && !timings.time("canWrite") { dir.canWrite() }) {
            return CopyResult.Failed("destination folder is not writable")
        }

        // `findFile` lists the whole folder and then asks the provider for every child's name, one query
        // each: on a Drive folder of a thousand files that is a thousand round trips, twice per copy, and
        // it grows with every file copied. A caller that already holds the listing says so instead.
        val existing = if (known != null) {
            known.existingUri?.let { DocumentFile.fromSingleUri(context, it) }
        } else {
            timings.time("findFile") { runCatching { dir.findFile(displayName) }.getOrNull() }
        }
        // An empty leftover to swap for the new copy once that is whole (C50); never deleted before then.
        var replacingEmpty: DocumentFile? = null
        var emptyRemoved = false
        if (existing != null) {
            val existingSize = if (known != null) known.existingSize
            else runCatching { existing.length() }.getOrDefault(-1L)
            when (CloudCopyPolicy.verdict(existingSize, sourceSize)) {
                ExistingCopyVerdict.COMPLETE -> {
                    if (existingSize != 0L || sourceSize <= 0L) return CopyResult.AlreadyPresent(existing.uri)
                    // Reports 0 bytes: unsettled at first (Q47), an empty leftover once it is old enough (C50).
                    val modifiedMs = runCatching { existing.lastModified() }.getOrDefault(0L)
                    if (!EmptyDriveCopyPolicy.isStaleEmpty(existingSize, sourceSize, modifiedMs, System.currentTimeMillis())) {
                        RescueLog.drive(
                            context,
                            SafeLine.of(
                                RescueLines.SAF_ZERO_BYTES, Arg.recording(displayName),
                                Arg.line(
                                    if (modifiedMs > 0L) SafeLine.of(RescueLines.SAF_AGE_MIN, Arg.count(((System.currentTimeMillis() - modifiedMs) / 60_000L).toInt()))
                                    else SafeLine.of(RescueLines.SAF_AGE_UNKNOWN),
                                ),
                            ),
                        )
                        return CopyResult.AlreadyPresent(existing.uri)
                    }
                    RescueLog.drive(context, SafeLine.of(RescueLines.SAF_ZERO_OVER_DAY, Arg.recording(displayName)))
                    replacingEmpty = existing
                }
                ExistingCopyVerdict.PARTIAL -> {
                    AppLogger.w(TAG, "Replacing a truncated ${CallEndLog.safeName(displayName)} ($existingSize of $sourceSize bytes)")
                    if (runCatching { existing.delete() }.getOrDefault(false).not()) {
                        return CopyResult.Failed("the truncated copy ${CallEndLog.safeName(displayName)} could not be removed")
                    }
                }
            }
        }

        // A whole staged copy left by a failed publish (after an empty document was replaced) is published as it is.
        if (existing == null) {
            val leftover = if (known != null) known.stagingUri?.let { DocumentFile.fromSingleUri(context, it) }
            else runCatching { dir.findFile(CloudCopyPolicy.stagingNameFor(displayName)) }.getOrNull()
            val leftoverSize = leftover?.let { runCatching { it.length() }.getOrDefault(-1L) } ?: -1L
            if (leftover != null && EmptyDriveCopyPolicy.canPublishLeftover(leftoverSize, sourceSize, finalNameExists = false)) {
                val renamed = runCatching { DocumentsContract.renameDocument(context.contentResolver, leftover.uri, displayName) }
                if (renamed.isSuccess) {
                    RescueLog.drive(context, SafeLine.of(RescueLines.SAF_STAGED_PUBLISHED, Arg.recording(displayName)))
                    return CopyResult.Copied(renamed.getOrNull() ?: leftover.uri, leftoverSize)
                }
                RescueLog.drive(
                    context,
                    SafeLine.of(
                        RescueLines.SAF_STAGED_FAILED_AGAIN, Arg.recording(displayName),
                        renamed.exceptionOrNull()?.let { Arg.failure(it) } ?: Arg.line(SafeLine.of(RescueLines.SAF_WORD_NULL)),
                    ),
                )
            }
        }

        // A leftover from an attempt that was killed mid-stream; it holds no value, only bytes.
        if (known != null) {
            known.stagingUri?.let { stale ->
                timings.time("deleteStaging") { runCatching { DocumentFile.fromSingleUri(context, stale)?.delete() } }
            }
        } else {
            timings.time("findStaging") {
                runCatching { dir.findFile(CloudCopyPolicy.stagingNameFor(displayName))?.delete() }
            }
        }

        val staged = timings.time("create") { dir.createFile(mimeType, CloudCopyPolicy.stagingNameFor(displayName)) }
            ?: return CopyResult.Failed("staging document for ${CallEndLog.safeName(displayName)} could not be created")
        // Renaming is how the copy is published. A provider that cannot rename (rare) gets the plain
        // write instead — the size check above still heals a truncated result on the following attempt.
        // Asked once per provider: the answer is the same for every document it serves.
        if (!timings.time("renameCheck") { supportsRenameCached(context, staged.uri) }) {
            runCatching { staged.delete() }
            if (replacingEmpty != null) {
                // Without rename the swap cannot be made safely; the empty document stays as it was.
                RescueLog.drive(context, SafeLine.of(RescueLines.SAF_NO_RENAME, Arg.recording(displayName)))
                return CopyResult.AlreadyPresent(replacingEmpty.uri)
            }
            AppLogger.i(TAG, "Destination provider cannot rename; writing ${CallEndLog.safeName(displayName)} directly")
            return streamInto(context, srcUri, dir, displayName, mimeType, timings)
        }

        val bytes = streamBytes(context, srcUri, staged.uri, timings)
            ?: return CopyResult.Failed("streaming ${CallEndLog.safeName(displayName)} into the staging document failed")
                .also { runCatching { staged.delete() } }

        if (replacingEmpty != null) {
            val oldSizeNow = runCatching { replacingEmpty.length() }.getOrDefault(-1L)
            when (EmptyDriveCopyPolicy.swapDecision(oldSizeNow, bytes, sourceSize)) {
                EmptyDriveCopyPolicy.Swap.KEEP_EXISTING -> {
                    runCatching { staged.delete() }
                    RescueLog.drive(context, SafeLine.of(RescueLines.SAF_FILLED_MEANWHILE, Arg.recording(displayName), Arg.bytes(oldSizeNow)))
                    return CopyResult.AlreadyPresent(replacingEmpty.uri)
                }
                EmptyDriveCopyPolicy.Swap.DISCARD_STAGED -> {
                    runCatching { staged.delete() }
                    return CopyResult.Failed("the new copy of ${CallEndLog.safeName(displayName)} was $bytes of $sourceSize bytes; the empty document was left in place")
                }
                EmptyDriveCopyPolicy.Swap.PUBLISH -> {
                    // The new copy is whole, so what goes is an empty document.
                    if (!runCatching { replacingEmpty.delete() }.getOrDefault(false)) {
                        runCatching { staged.delete() }
                        return CopyResult.Failed("the empty ${CallEndLog.safeName(displayName)} could not be removed to publish the new copy")
                    }
                    emptyRemoved = true
                    RescueLog.drive(context, SafeLine.of(RescueLines.SAF_EMPTY_REMOVED, Arg.recording(displayName), Arg.bytes(bytes)))
                }
            }
        }

        val published = timings.time("rename") {
            runCatching {
                DocumentsContract.renameDocument(context.contentResolver, staged.uri, displayName)
            }
        }.getOrElse { e ->
            if (emptyRemoved) {
                // The empty document is gone and this staged one is the only whole copy in Drive: it stays, and the next
                // attempt publishes it (EmptyDriveCopyPolicy.canPublishLeftover) instead of uploading again.
                RescueLog.drive(context, SafeLine.of(RescueLines.SAF_PUBLISH_FAILED, Arg.recording(displayName), Arg.failure(e)))
                return CopyResult.Failed("publishing ${CallEndLog.safeName(displayName)} failed, the staged copy was kept: ${CallEndLog.failureClass(e)}")
            }
            runCatching { staged.delete() }
            return CopyResult.Failed("publishing ${CallEndLog.safeName(displayName)} failed: ${CallEndLog.failureClass(e)}")
        }
        // renameDocument returns null when the document keeps its URI — the rename still happened.
        return CopyResult.Copied(published ?: staged.uri, bytes)
    }

    /** Plain create-and-write, for destinations that do not support renaming a document. */
    private fun streamInto(
        context: Context,
        srcUri: Uri,
        dir: DocumentFile,
        displayName: String,
        mimeType: String,
        timings: CopyTimings,
    ): CopyResult {
        val dest = timings.time("create") { dir.createFile(mimeType, displayName) }
            ?: return CopyResult.Failed("${CallEndLog.safeName(displayName)} could not be created")
        val bytes = streamBytes(context, srcUri, dest.uri, timings)
            ?: return CopyResult.Failed("streaming ${CallEndLog.safeName(displayName)} failed")
                .also { runCatching { dest.delete() } }
        return CopyResult.Copied(dest.uri, bytes)
    }

    /** Streams [srcUri] into [destUri] write-only. Returns the byte count, or null if anything failed. */
    private fun streamBytes(context: Context, srcUri: Uri, destUri: Uri, timings: CopyTimings): Long? = runCatching {
        // Each step timed on its own: `close` is where a cloud provider takes the file for real, so the
        // minutes a Drive copy can cost may hide there rather than in the byte copy.
        val input = timings.time("openSource") { context.contentResolver.openInputStream(srcUri) }
        input?.use {
            val output = timings.time("openDest") { context.contentResolver.openOutputStream(destUri, "w") }
            output?.let { out ->
                val n = try {
                    timings.time("copy") { input.copyTo(out) }
                } catch (e: Throwable) {
                    runCatching { out.close() }
                    throw e
                }
                timings.time("close") { out.close() }
                n
            }
        }
    }.getOrElse { e ->
        AppLogger.w(TAG, "Copy stream failed: ${e.javaClass.simpleName}")
        null
    }

    /** Providers (by authority) already seen to support renaming; only a yes is remembered. */
    private val renameSupported = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun supportsRenameCached(context: Context, uri: Uri): Boolean {
        val authority = uri.authority ?: return supportsRename(context, uri)
        if (authority in renameSupported) return true
        return supportsRename(context, uri).also { if (it) renameSupported += authority }
    }

    /**
     * What a caller that has already listed the destination folder knows about this one file: the
     * document that carries its final name (and its length), and a leftover staging document. Lets
     * [copyFileToFolder] skip its own folder searches.
     */
    class KnownDest(val existingUri: Uri?, val existingSize: Long, val stagingUri: Uri?)

    /**
     * Lists [folderUri] in ONE provider query: name, document id and length of every child.
     *
     * `DocumentFile.listFiles()` followed by `name` and `length()` on each child is one query per child
     * per property — thousands of round trips on a big Drive folder, each one a chance for the provider to
     * stall. Returns null when the folder cannot be read at all (an empty folder is an empty listing).
     */
    fun listChildren(context: Context, folderUri: Uri): DriveCopyProtocol.Listing? =
        listChildrenWithReason(context, folderUri).first

    /**
     * [listChildren] that also says WHY it returned nothing: the exception's type and message, "the provider
     * returned no cursor", or that the provider was still loading the folder.
     *
     * A cloud provider answers a folder it is still fetching with a partial cursor flagged
     * [DocumentsContract.EXTRA_LOADING]. Taken as the folder's contents, every name missing from it looked absent
     * and was uploaded again as a second document (review C29). While the flag is set this reads again on the
     * provider's change notification on that cursor or every [CloudCopyPolicy.LIST_LOADING_POLL_MS], whichever
     * comes first (a notification sent before the observer was registered, or a provider with no notification
     * URI, then costs seconds, not the whole wait), within [loadingWaitMs]; a folder still loading after that is
     * a failed listing with its reason, never a partial one.
     */
    fun listChildrenWithReason(
        context: Context,
        folderUri: Uri,
        loadingWaitMs: Long = CloudCopyPolicy.LIST_LOADING_WAIT_MS,
        /** The elapsed clock of the loading wait; a test passes a running one (Robolectric pauses SystemClock). */
        now: () -> Long = SystemClock::elapsedRealtime,
    ): Pair<DriveCopyProtocol.Listing?, String?> = runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(folderUri)
        val docId = runCatching { DocumentsContract.getDocumentId(folderUri) }.getOrDefault(treeId)
        // walk-filter: the Drive copier finds its own `x.cvpart.<ext>` leftovers in this listing (DriveCopyHandler:186), so it is NOT
        // filtered here. Its other readers (RecordingSidecars, RecordingDeleter) look up exact sidecar names, which a hidden or staging
        // name never is, so none of them can take one for a recording.
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folderUri, docId)
        listUntilLoaded(loadingWaitMs, now) { readChildren(context, folderUri, children) }
    }.getOrElse { e ->
        AppLogger.w(TAG, "Could not list $folderUri: ${e.message}")
        null to CallEndLog.failureClass(e)
    }

    /**
     * One folder, in ONE provider query (G16 §3.2, #381): every child's name, URI, size, modified time and MIME type, from
     * [listChildrenWithReason] (its loading wait included). Null when the folder could not be read: no cursor, a throw, or still
     * loading after [loadingWaitMs]. Null is "unknown", never "empty"; an empty folder is an empty listing.
     *
     * A name for which [RecordingNames.isNeverARecording] is true (a dot-name, a publish's `.cvpart` staging name) is dropped HERE,
     * so no walk built on this can take one for a recording (r3 N3).
     */
    fun listFolder(context: Context, folder: Uri, loadingWaitMs: Long = CloudCopyPolicy.LIST_LOADING_WAIT_MS): FolderListing? =
        listFolderWithReason(context, folder, loadingWaitMs).first

    /** [listFolder] with the reason when the folder could not be read (a caller that logs it always-on). */
    fun listFolderWithReason(context: Context, folder: Uri, loadingWaitMs: Long = CloudCopyPolicy.LIST_LOADING_WAIT_MS): Pair<FolderListing?, String?> {
        val (listing, why) = listChildrenWithReason(context, folder, loadingWaitMs)
        if (listing == null) {
            AppLogger.w(TAG, "A folder could not be listed: ${why ?: "no reason given"}")
            return null to why
        }
        val entries = listing.names.indices.mapNotNull { i ->
            val name = listing.names[i]
            if (RecordingNames.isNeverARecording(name)) return@mapNotNull null
            FolderListing.Entry(
                name = name,
                uri = listing.uris[i],
                size = listing.sizes[i].takeIf { it >= 0L },
                mtime = listing.lastModified.getOrNull(i)?.takeIf { it >= 0L },
                mime = listing.mimes.getOrNull(i),
            )
        }
        return FolderListing(entries) to null
    }

    /** What [listFolder] read: one [Entry] per child, in the provider's order. */
    class FolderListing(val entries: List<Entry>) {
        /** One child. [size] and [mtime] are null when the provider did not say; [mime] is null when it gave none. */
        data class Entry(val name: String, val uri: Uri, val size: Long?, val mtime: Long?, val mime: String?)
    }

    /** How a listing's reason starts when the provider was still loading the folder at the end of the wait (G16 T3: no listing). */
    const val STILL_LOADING = "the provider was still loading the folder"

    /**
     * One read of a folder's children: the rows, whether the provider says it is still loading them, a way to
     * wait (up to a limit) for the provider's next change notification, and the cursor's close.
     */
    internal class ChildrenRead(
        val listing: DriveCopyProtocol.Listing,
        val loading: Boolean,
        val awaitChange: (Long) -> Unit,
        val close: () -> Unit,
    )

    /**
     * Reads with [read] until the provider stops saying it is loading, waiting in between for its change
     * notification or [pollMs], whichever comes first, for at most [waitMs] in all. Null with the reason when [read] gets no cursor or the folder is
     * still loading at the end.
     */
    internal fun listUntilLoaded(
        waitMs: Long,
        now: () -> Long,
        pollMs: Long = CloudCopyPolicy.LIST_LOADING_POLL_MS,
        read: () -> ChildrenRead?,
    ): Pair<DriveCopyProtocol.Listing?, String?> {
        val deadline = now() + waitMs
        var reads = 0
        while (true) {
            val r = read() ?: return null to "the provider returned no cursor for the folder's children"
            reads++
            try {
                if (!r.loading) {
                    if (reads > 1) AppLogger.i(TAG, "Folder listing complete after $reads reads (the provider was loading it)")
                    return r.listing to null
                }
                val left = deadline - now()
                if (left <= 0) {
                    val why = "$STILL_LOADING after ${waitMs}ms ($reads reads, " +
                        "${r.listing.names.size} entries so far); a partial listing is not used"
                    AppLogger.w(TAG, why)
                    return null to why
                }
                r.awaitChange(minOf(left, pollMs))
            } finally {
                r.close()
            }
        }
    }

    private fun readChildren(context: Context, folderUri: Uri, children: Uri): ChildrenRead? {
        val c = context.contentResolver.query(
            children,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null, null, null,
        ) ?: return null
        try {
            val names = ArrayList<String>()
            val uris = ArrayList<Uri>()
            val sizes = ArrayList<Long>()
            val modified = ArrayList<Long>()
            val mimes = ArrayList<String?>()
            // By name, not position: a provider (or a test cursor) may answer fewer columns than were asked for.
            val modifiedAt = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val mimeAt = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                names += name
                uris += DocumentsContract.buildDocumentUriUsingTree(folderUri, c.getString(0))
                sizes += if (c.isNull(2)) -1L else c.getLong(2)
                modified += if (modifiedAt < 0 || c.isNull(modifiedAt)) -1L else c.getLong(modifiedAt)
                mimes += if (mimeAt < 0 || c.isNull(mimeAt)) null else c.getString(mimeAt)
            }
            val loading = isLoading(c)
            // Registered before the wait, on the cursor itself: the provider notifies whatever URI it set on it.
            val changed = CountDownLatch(1)
            if (loading) {
                c.registerContentObserver(object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) = changed.countDown()
                })
            }
            return ChildrenRead(
                DriveCopyProtocol.Listing(names, uris, sizes, modified, mimes), loading,
                awaitChange = { left -> changed.await(left, TimeUnit.MILLISECONDS) },
                close = { c.close() },
            )
        } catch (t: Throwable) {
            c.close()
            throw t
        }
    }

    /** True when the provider flagged [c] as a partial answer it is still filling ([DocumentsContract.EXTRA_LOADING]). */
    internal fun isLoading(c: Cursor): Boolean = c.extras?.getBoolean(DocumentsContract.EXTRA_LOADING, false) == true

    /** Why a folder is not usable: one of four fixed sentences (as their words), or the failure the check itself threw. */
    private sealed interface FolderProblem {
        class Words(val word: DriveLines) : FolderProblem
        class Failed(val failure: Throwable) : FolderProblem
    }

    private fun folderProblemOf(context: Context, folderUri: Uri?): FolderProblem? = runCatching<FolderProblem?> {
        if (folderUri == null) return@runCatching FolderProblem.Words(DriveLines.FOLDER_PROBLEM_NONE)
        val directory = DocumentFile.fromTreeUri(context, folderUri)
            ?: return@runCatching FolderProblem.Words(DriveLines.FOLDER_PROBLEM_NO_DOCUMENT)
        if (!directory.exists()) return@runCatching FolderProblem.Words(DriveLines.FOLDER_PROBLEM_MISSING)
        if (!directory.canWrite()) return@runCatching FolderProblem.Words(DriveLines.FOLDER_PROBLEM_NOT_WRITABLE)
        null
    }.getOrElse { FolderProblem.Failed(it) }

    /**
     * Why [folderUri] is not a usable destination, or null when it is. The same test as [isFolderValid],
     * split so the log says WHICH part failed (no document, does not exist, not writable) and any exception.
     * The text form, for callers that show or compare it; an always-on line takes [folderProblemLine].
     */
    fun folderProblem(context: Context, folderUri: Uri?): String? = when (val p = folderProblemOf(context, folderUri)) {
        null -> null
        is FolderProblem.Words -> SafeLine.of(p.word).render()
        is FolderProblem.Failed -> CallEndLog.failureClass(p.failure)
    }

    /**
     * [folderProblem] as a typed line for the always-on log (BabApps #484 S2 r2 M1): the four sentences are our closed words and a
     * failure is [Arg.failure] (class, errno or our frame), never text of ours put through a skeleton. Null when the folder is usable.
     */
    fun folderProblemLine(context: Context, folderUri: Uri?): SafeLine? = when (val p = folderProblemOf(context, folderUri)) {
        null -> null
        is FolderProblem.Words -> SafeLine.of(p.word)
        is FolderProblem.Failed -> SafeLine.of(RescueLines.WAITING_WHY_PROBLEM, Arg.failure(p.failure))
    }

    /**
     * The byte length the provider reports for the document at [uri], or -1 when it will not say. Used to
     * verify a Drive copy before the device copy is deleted: one query, no folder search.
     */
    fun documentSize(context: Context, uri: Uri): Long = runCatching {
        context.contentResolver.query(
            uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null,
        )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
    }.getOrDefault(-1L)

    /** True when the document at [uri] can be renamed — the mechanism the atomic publish relies on. */
    private fun supportsRename(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.query(
            uri, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null
        )?.use { cursor ->
            cursor.moveToFirst() &&
                (cursor.getInt(0) and DocumentsContract.Document.FLAG_SUPPORTS_RENAME) != 0
        } ?: false
    }.getOrDefault(false)

    /**
     * Deletes [doc] and says so when it does not happen.
     *
     * [DocumentFile.delete] reports a refusal by **returning false**, not by throwing, so the common
     * `runCatching { doc.delete() }` idiom silently accepts a cleanup that never ran. That is how empty
     * recordings piled up in a user's folder: the guard that rejects a 0-byte capture asked for it to be
     * deleted, the provider declined, and nothing in the log ever mentioned it.
     *
     * @param doc  the document to remove; null means there was nothing to delete, which is not a failure.
     * @param what a short description of the document, for the log line ("the empty recording 'x.ogg'").
     * @return true when the document is gone (or was never there).
     */
    fun deleteDocument(doc: DocumentFile?, what: String): Boolean {
        if (doc == null) return true
        val deleted = runCatching { doc.delete() }.getOrElse { e ->
            AppLogger.w(TAG, "Deleting $what threw: ${e.message}")
            false
        }
        if (!deleted) AppLogger.w(TAG, "Deleting $what was refused by the provider; it stays in the folder")
        return deleted
    }

    /**
     * Returns the byte length of the document at [uri], or -1 if unknown.
     *
     * @param context App context used to resolve the [DocumentFile].
     * @param uri     The content URI of the document to measure.
     * @return The file size in bytes, or -1 if unavailable.
     */
    fun fileSize(context: Context, uri: Uri): Long =
        runCatching { DocumentFile.fromSingleUri(context, uri)?.length() ?: -1L }.getOrDefault(-1L)
}
