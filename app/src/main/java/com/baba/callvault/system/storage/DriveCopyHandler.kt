/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines
import java.io.File

/**
 * What the Drive copier ([DriveCopyService], the `:drive` process) does with one message. Only that process
 * runs it since the in-app copier was removed (review C11).
 *
 * Every failure here ends in a reply that carries a reason, and in a journal line: there is no path that
 * returns "failed" without saying why.
 */
object DriveCopyHandler {

    /**
     * Test hook for the drive2 build: when true, the `:drive` process refuses to list, to show the sweep's
     * bounded copier restarts and their log lines on a phone. False in every shipped
     * build; a unit test fails if it is ever committed as true.
     */
    const val TEST_FORCE_LIST_FAILURE = false

    /**
     * Test hooks for the drive3 build, both off (0 / false) in every shipped build and checked by a unit test:
     * [TEST_PAD_LIST_TO] makes the copier's listing look that many entries long; [TEST_SEND_LIST_INLINE]
     * sends it the old way, inside the reply, to show the too-large reply failing fast.
     */
    const val TEST_PAD_LIST_TO = 0
    const val TEST_SEND_LIST_INLINE = false

    private const val VERIFY_RETRIES = 4
    private const val VERIFY_WAIT_MS = 500L

    fun handle(context: Context, what: Int, data: Bundle): Bundle {
        fun log(line: SafeLine) = DriveCopyJournal.record(context, line, fromCopier = true)
        val start = SystemClock.elapsedRealtime()
        return try {
            when (what) {
                DriveCopyProtocol.MSG_LIST -> list(context, data, start, ::log)
                DriveCopyProtocol.MSG_COPY -> copy(context, data, start, ::log)
                DriveCopyProtocol.MSG_PRESENCE -> presence(context, data, start, ::log)
                DriveCopyProtocol.MSG_VERIFY -> MoveProofReader.verify(context, data, start, ::log)
                DriveCopyProtocol.MSG_STAT -> MoveProofReader.stat(context, data, start, ::log)
                else -> {
                    log(SafeLine.of(DriveLines.HANDLER_UNKNOWN_MESSAGE, Arg.count(what)))
                    DriveCopyProtocol.failureReply("unknown message $what")
                }
            }
        } catch (t: Throwable) {
            log(SafeLine.of(DriveLines.HANDLER_THREW, Arg.count(what), Arg.failure(t), Arg.ms(SystemClock.elapsedRealtime() - start)))
            DriveCopyProtocol.failureReply(CallEndLog.failureClass(t))
        }
    }

    private fun list(
        context: Context, data: Bundle, start: Long, log: (SafeLine) -> Unit,
    ): Bundle {
        @Suppress("DEPRECATION")
        val folder = data.getParcelable<android.net.Uri>(DriveCopyProtocol.K_FOLDER)
        log(SafeLine.of(DriveLines.HANDLER_LIST_RECEIVED, Arg.line(DriveDiagnostics.uriTag(folder)), Arg.line(DriveDiagnostics.permission(context, folder)), Arg.line(DriveDiagnostics.memory(context))))
        fun fail(reason: String, logged: SafeLine): Bundle {
            log(SafeLine.of(DriveLines.HANDLER_LIST_FAILED_AFTER, Arg.ms(SystemClock.elapsedRealtime() - start), Arg.line(logged)))
            return DriveCopyProtocol.failureReply(reason)
        }
        if (folder == null) return fail("the request carried no folder", SafeLine.of(DriveLines.LIST_WHY_NO_FOLDER))
        if (TEST_FORCE_LIST_FAILURE) return fail("TEST HOOK: forced list failure in the copier process", SafeLine.of(DriveLines.LIST_WHY_TEST_HOOK))
        // Typed: the four sentences as words, a failure as Arg.failure; our own failure text never goes through a skeleton (R2 H1).
        SafHelper.folderProblemLine(context, folder)?.let { return fail("folder not usable: ${it.render()}", SafeLine.of(DriveLines.LIST_WHY_FOLDER_UNUSABLE, Arg.line(it))) }
        return listFolderReply(context, folder) { log(SafeLine.of(DriveLines.HANDLER_LIST_OUTCOME_AFTER, Arg.line(it), Arg.ms(SystemClock.elapsedRealtime() - start))) }
    }

    /**
     * MSG_LIST after its folder check: one listing of [folder], as the reply. A provider still loading the folder after [loadingWaitMs]
     * is a failed listing flagged K_LOADING (G16 T3: no listing at all, never an empty one); any other failure is a plain failure.
     * [log] gets each outcome (the caller adds the timing).
     */
    internal fun listFolderReply(
        context: Context,
        folder: android.net.Uri,
        loadingWaitMs: Long = CloudCopyPolicy.LIST_LOADING_WAIT_MS,
        now: () -> Long = SystemClock::elapsedRealtime,
        log: (SafeLine) -> Unit,
    ): Bundle {
        val (listing, why) = SafHelper.listChildrenWithReason(context, folder, loadingWaitMs, now)
        if (listing == null) {
            val reason = "listing failed: ${why ?: "no reason given"}"
            log(SafeLine.of(DriveLines.LIST_FAILED, Arg.line(SafeLine.of(DriveLines.LIST_WHY_LISTING_FAILED, DriveLogArgs.listingWhy(why)))))
            val loading = why?.startsWith(SafHelper.STILL_LOADING) == true
            return DriveCopyProtocol.listFailureReply(reason, loading = loading)
        }
        var answer: DriveCopyProtocol.Listing = listing
        if (TEST_PAD_LIST_TO > listing.names.size) {
            // Test hook: make the folder look big enough to overflow a binder reply.
            val extra = TEST_PAD_LIST_TO - listing.names.size
            val padUri = folder
            answer = DriveCopyProtocol.Listing(
                listing.names + List(extra) { "test-pad-entry-${it.toString().padStart(5, '0')}-with-a-realistic-length-recording-name.ogg" },
                listing.uris + List(extra) { padUri },
                listing.sizes + List(extra) { 1L },
            )
            log(SafeLine.of(DriveLines.LIST_TEST_PADDED, Arg.count(listing.names.size), Arg.count(answer.names.size)))
        }
        log(SafeLine.of(DriveLines.LIST_OK, Arg.count(answer.names.size)))
        // The reply crosses the binder, which cannot carry a big listing: it goes through a file (see
        // [DriveCopyProtocol.listReplyViaFile]). Inline only under the drive3 test hook.
        if (TEST_SEND_LIST_INLINE) return DriveCopyProtocol.listReply(answer)
        return try {
            val dir = DriveCopyProtocol.listDir(context)
            DriveCopyProtocol.listDirProblem(context)?.let { problem ->
                log(SafeLine.of(DriveLines.LIST_FAILED, DriveLogArgs.listDirProblem(problem)))
                return DriveCopyProtocol.failureReply(problem)
            }
            DriveCopyProtocol.sweepOldListDirOnce(context)
            DriveCopyProtocol.sweepStaleListFiles(dir)
            val reply = DriveCopyProtocol.listReplyViaFile(answer, dir)
            log(SafeLine.of(DriveLines.LIST_WRITTEN_TO_FILE, Arg.count(answer.names.size), Arg.bytes(reply.getLong(DriveCopyProtocol.K_LIST_BYTES))))
            reply
        } catch (t: Throwable) {
            val reason = "the list file could not be written: ${CallEndLog.failureClass(t)}"
            log(SafeLine.of(DriveLines.LIST_FAILED, Arg.line(SafeLine.of(DriveLines.LIST_WHY_FILE_NOT_WRITTEN, Arg.failure(t)))))
            DriveCopyProtocol.failureReply(reason)
        }
    }

    /**
     * G16 §3.1: does the one Drive document in the request still exist? Opened here, in the copier, never in the app (C11, M11). The
     * journal line carries the answer and the exception class only: never the URI, which holds the recording's name.
     */
    private fun presence(context: Context, data: Bundle, start: Long, log: (SafeLine) -> Unit): Bundle {
        @Suppress("DEPRECATION")
        val uri = data.getParcelable<android.net.Uri>(DriveCopyProtocol.K_URI)
        if (uri == null) {
            log(SafeLine.of(DriveLines.PRESENCE_REFUSED))
            return DriveCopyProtocol.failureReply("bad presence request")
        }
        val fault = com.baba.callvault.server.DebugFaults.current().text(com.baba.callvault.server.DebugFaults.Fault.G16_PRESENCE)
        var thrown: Throwable? = null
        val answer = when (fault) {
            // Debug builds only (G16 §0): the answer for device runs; "timeout" holds the copier past the app's 15 s limit.
            "gone" -> DriveCopyProtocol.Presence.GONE
            "present" -> DriveCopyProtocol.Presence.PRESENT
            "unknown" -> DriveCopyProtocol.Presence.UNKNOWN
            "timeout" -> { Thread.sleep(DEBUG_TIMEOUT_HOLD_MS); DriveCopyProtocol.Presence.UNKNOWN }
            else -> classifyOpen(
                open = { context.contentResolver.openFileDescriptor(uri, "r") },
                validated = { com.baba.callvault.system.storage.DocumentProbe.networkValidated(context) },
                onThrown = { thrown = it },
            )
        }
        val exception = thrown?.let { Arg.failure(it) } ?: DriveLogArgs.word(DriveLines.W_NONE_WORD)
        val tookMs = Arg.ms(SystemClock.elapsedRealtime() - start)
        log(
            if (fault == null) SafeLine.of(DriveLines.PRESENCE_ANSWERED, Arg.code(answer), exception, tookMs)
            else SafeLine.of(DriveLines.PRESENCE_ANSWERED_FAULT, Arg.code(answer), exception, DriveLogArgs.reasonText(fault), tookMs),
        )
        return DriveCopyProtocol.presenceReply(answer)
    }

    /** How long the `g16_presence=timeout` debug fault holds the copier: past the app's per-URI limit. */
    private const val DEBUG_TIMEOUT_HOLD_MS = 20_000L

    /**
     * The presence answer from one open (G16 §3.1 answers table), read where the open happens. Measured on the OP9 (2026-11-03): after
     * a folder was deleted for good in Drive, the provider still answered queries with the deleted files' cached name and size, and
     * only OPENING them failed, with FileNotFoundException ("StorageFileLoadException[io_error]"). Offline the same exception means
     * nothing, so it is [DriveCopyProtocol.Presence.GONE] only when [validated] says the network is validated, read after the open
     * failed. A descriptor is PRESENT (and closed at once); a null descriptor or any other exception is UNKNOWN. [onThrown] gets the
     * exception, for the journal (which prints its class and our frame, never its message).
     */
    fun classifyOpen(
        open: () -> android.os.ParcelFileDescriptor?,
        onThrown: (Throwable) -> Unit = {},
        validated: () -> Boolean,
    ): DriveCopyProtocol.Presence {
        return try {
            open()?.use { DriveCopyProtocol.Presence.PRESENT } ?: DriveCopyProtocol.Presence.UNKNOWN
        } catch (e: java.io.FileNotFoundException) {
            onThrown(e)
            if (runCatching(validated).getOrDefault(false)) DriveCopyProtocol.Presence.GONE else DriveCopyProtocol.Presence.UNKNOWN
        } catch (e: Exception) {
            onThrown(e)
            DriveCopyProtocol.Presence.UNKNOWN
        }
    }

    private fun copy(context: Context, data: Bundle, start: Long, log: (SafeLine) -> Unit): Bundle {
        val r = DriveCopyProtocol.readCopyRequest(data)
        if (r == null) {
            log(SafeLine.of(DriveLines.COPY_REFUSED))
            return DriveCopyProtocol.failureReply("bad copy request")
        }
        log(SafeLine.of(DriveLines.COPY_RECEIVED, Arg.recording(r.name), Arg.bytes(r.sourceSize), Arg.flag(r.lookup)))
        val timings = CopyTimings()
        val known = if (r.lookup) lookUp(context, r, timings, log) else SafHelper.KnownDest(r.existing, r.existingSize, r.staging)
        val result = SafHelper.copyFileToFolder(context, r.src, r.folder, r.name, r.mime, r.sourceSize, timings, known)
        // The length the provider reports for the document the copy ended in: what a delete of the device
        // copy is later checked against. One query by URI, timed with the rest.
        // A cloud provider can report 0 or nothing for a moment after the write (seen on the first file of a
        // run, 2026-11-17), so an unsettled length is asked again a few times before it counts as "unverified".
        var verifyTries = 0
        fun verified(uri: android.net.Uri): Long = timings.time("verify") {
            var size = SafHelper.documentSize(context, uri)
            while (size != r.sourceSize && size <= 0L && verifyTries < VERIFY_RETRIES) {
                verifyTries++
                Thread.sleep(VERIFY_WAIT_MS)
                size = SafHelper.documentSize(context, uri)
            }
            size
        }
        val driveSize = when (result) {
            is SafHelper.CopyResult.Copied -> verified(result.uri)
            is SafHelper.CopyResult.AlreadyPresent -> verified(result.uri)
            is SafHelper.CopyResult.Failed -> -1L
        }
        val kind = when (result) {
            is SafHelper.CopyResult.Copied -> DriveLogArgs.word(DriveLines.COPY_KIND_COPIED)
            is SafHelper.CopyResult.AlreadyPresent -> DriveLogArgs.word(DriveLines.COPY_KIND_ALREADY)
            is SafHelper.CopyResult.Failed -> Arg.line(SafeLine.of(DriveLines.COPY_KIND_FAILED, DriveLogArgs.copyFailure(result.reason)))
        }
        val doneMs = Arg.ms(SystemClock.elapsedRealtime() - start)
        log(
            if (verifyTries > 0) SafeLine.of(DriveLines.COPY_DONE_RETRIED, Arg.recording(r.name), kind, doneMs, Arg.bytes(driveSize), Arg.count(verifyTries))
            else SafeLine.of(DriveLines.COPY_DONE, Arg.recording(r.name), kind, doneMs, Arg.bytes(driveSize)),
        )
        // Round 4b (Q36): the document's lastModified, read from the provider after the stream was closed (as the size above), so the
        // evidence of a fresh upload can be checked for change later. Unreadable is -1: no UPLOAD evidence then.
        val driveMtime = when (result) {
            is SafHelper.CopyResult.Copied -> documentMtime(context, result.uri)
            else -> -1L
        }
        return DriveCopyProtocol.copyReply(result, timings, driveSize, r.name, driveMtime)
    }

    /** The document's COLUMN_LAST_MODIFIED, or -1 when unknown. */
    internal fun documentMtime(context: Context, uri: android.net.Uri): Long = runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0L } else null
        }
    }.getOrNull() ?: -1L

    /**
     * The destination of an after-call copy (the caller has not listed the folder), from ONE listing of it:
     * `findFile` asks the provider for every child's name one query at a time, twice per copy, which on a big
     * Drive folder could outlast the copy's time limit on every attempt (review C28). Null (so
     * [SafHelper.copyFileToFolder] searches with `findFile` as before) only when that listing fails, with its
     * reason in the journal.
     */
    private fun lookUp(
        context: Context, r: DriveCopyProtocol.Request, timings: CopyTimings, log: (SafeLine) -> Unit,
    ): SafHelper.KnownDest? {
        val (listing, why) = timings.time("list") { SafHelper.listChildrenWithReason(context, r.folder) }
        if (listing == null) {
            log(SafeLine.of(DriveLines.COPY_LOOKUP_FAILED, Arg.recording(r.name), DriveLogArgs.listingWhy(why)))
            return null
        }
        return knownDestFrom(listing, r.name) { log(SafeLine.of(DriveLines.HANDLER_PREFIXED, Arg.line(it))) }
    }

    /**
     * What [listing] says about [name]: the document carrying exactly that name and its listed length, and an
     * exactly-named staging leftover. Exact case only: Drive can hold "Call.m4a" and "call.m4a" side by side,
     * and a case-insensitive match could pick the other recording's document, judge it a truncated copy of
     * this one and delete it. A document that matches only when case is ignored is therefore treated as
     * unknown (no existing document: the copy uploads under the exact name) and reported to [log].
     * A listed length of 0 or -1 is passed on as it is; the copy treats it as complete, never as truncated
     * (device quirk Q47).
     */
    /**
     * A Drive name equal to [name] only when case is ignored, or null. Drive documents are matched by EXACT name
     * everywhere (the after-call copy and the sweep); this exists only to say so in the journal.
     */
    fun caseOnlyMatch(names: Iterable<String>, name: String): String? =
        names.firstOrNull { it != name && it.equals(name, ignoreCase = true) }

    /**
     * The journal line for a [caseOnlyMatch]: both names as their stamps (G12-B, design W3-G12 §3.7, G16 L10), since the
     * part that differs in case is the contact's name.
     */
    fun caseOnlyNote(name: String, other: String): SafeLine =
        SafeLine.of(DriveLines.CASE_ONLY_NOTE, Arg.recording(name), Arg.recording(other))

    fun knownDestFrom(
        listing: DriveCopyProtocol.Listing,
        name: String,
        log: (SafeLine) -> Unit = {},
    ): SafHelper.KnownDest {
        val existing = listing.names.indexOf(name)
        val leftover = listing.names.indexOf(CloudCopyPolicy.stagingNameFor(name))
        if (existing < 0) caseOnlyMatch(listing.names, name)?.let { log(caseOnlyNote(name, it)) }
        return SafHelper.KnownDest(
            existingUri = listing.uris.getOrNull(existing),
            existingSize = if (existing >= 0) listing.sizes[existing] else -1L,
            stagingUri = listing.uris.getOrNull(leftover),
        )
    }
}
