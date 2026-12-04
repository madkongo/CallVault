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
import android.provider.DocumentsContract
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import com.baba.callvault.integrations.adb.BoundedName

/**
 * The folder side of [StagedPublish] over SAF (G16 §2.4; round 2, M1): every provider call is its OWN bound through [BoundedCall],
 * on a slot named for this caller and publish (`publish:<caller>:<publishId>:<op>`), so a slow repair copy never starves a call-end
 * publish, and a whole publish never runs inside one bound (no nesting). A timeout, a busy slot or a failed thread start is
 * [StagedPublish.Unknown]. A query that the provider answers with "not found" (FileNotFoundException, zero rows, or
 * ExternalStorageProvider's IllegalArgumentException carrying it) is "gone"; any other failure throws.
 *
 * Bounds (each a timeout = UNKNOWN for that publish; the private copy and the registered part are kept):
 * - query, document-id lookup, listing, rename, delete, content key: [META_CAP_MS] (10 s);
 * - create: [CREATE_CAP_MS] (15 s);
 * - the copy: [writeCapMs] = 60 s + 1 s per 512 KB, at most 15 min; it checks [shouldStop] between 64 KB chunks.
 * - an optional [deadlineElapsedMs] caps every bound to what is left (G02-E's repair budget).
 */
object SafPublish {

    private const val TAG = "CV:SafPublish"
    const val META_CAP_MS = 10_000L
    const val CREATE_CAP_MS = 15_000L
    private const val WRITE_BASE_MS = 60_000L
    private const val WRITE_PER_BLOCK_MS = 1_000L
    private const val WRITE_BLOCK_BYTES = 512L * 1024
    private const val WRITE_MAX_MS = 15 * 60_000L
    private const val CHUNK = 64 * 1024

    /** The copy's bound: 60 s + 1 s per 512 KB, at most 15 min (round 2). */
    fun writeCapMs(bytes: Long): Long = (WRITE_BASE_MS + (bytes.coerceAtLeast(0L) / WRITE_BLOCK_BYTES) * WRITE_PER_BLOCK_MS).coerceAtMost(WRITE_MAX_MS)


    /** Round 3 (general L3): at most this many publish provider calls running at once, process-wide (stuck ones included). */
    const val MAX_RUNNING_CALLS = 8

    /** Test seam (round 3, M2): a fake provider for the real publish path. */
    @Volatile internal var safForTest: StagedPublish.Saf? = null

    /** The slot of [op] for attempt [publishId] of [caller]. */
    fun slot(caller: StagingRegister.Caller, publishId: String, op: String) = "${caller.name}:$publishId:$op"

    /** The folder adapter for one tree and one publish, writing [src]. */
    class TreeSaf(
        private val context: Context,
        private val tree: Uri,
        private val src: File,
        private val caller: StagingRegister.Caller,
        private val publishId: String,
        private val shouldStop: () -> Boolean = { false },
        private val deadlineElapsedMs: Long? = null,
        /** G02-E's debug fault REPAIR_CRASH_MID_COPY: kill the process half-way through the copy. */
        private val crashMidCopy: Boolean = false,
        private val log: (SafeLine) -> Unit = {},
    ) : StagedPublish.Saf {
        private val folderId: String = runCatching { DocumentsContract.getDocumentId(tree) }
            .getOrElse { DocumentsContract.getTreeDocumentId(tree) }

        /** ExternalStorageProvider ids are `<root>:<path>`; a child is the parent's id plus `/name`. */
        override val pathIds: Boolean = tree.authority == EXTERNAL_STORAGE && folderId.contains(':')

        /** The seven folder calls, by the name each has always had in the always-on line. */
        private enum class FolderOp { create, delete, key, list, query, rename, write }

        private fun <T : Any> bounded(op: FolderOp, capMs: Long, onTimeout: () -> Unit = {}, work: () -> T?): T? {
            val left = deadlineElapsedMs?.let { it - android.os.SystemClock.elapsedRealtime() } ?: Long.MAX_VALUE
            val cap = minOf(capMs, left)
            if (cap <= 0L) throw StagedPublish.Unknown("$op: no time left")
            // Round 3 (general L3): slots unique per publish defeat "one stuck thread per name", so cap the provider calls still
            // running process-wide; over the cap a new call is UNKNOWN at once, with no new thread.
            if (BoundedCall.runningCount(BoundedName.PUBLISH_FOLDER_STEP) >= MAX_RUNNING_CALLS) {
                log(SafeLine.of(RescueLines.PUBLISH_CALLS_RUNNING, Arg.count(MAX_RUNNING_CALLS)))
                throw StagedPublish.CapReached("$op: too many folder calls still running")
            }
            return when (val r = BoundedCall.run(
                BoundedName.PUBLISH_FOLDER_STEP, cap, { log(SafeLine.of(RescueLines.PUBLISH_STEP_NO_ANSWER, Arg.code(op))) }, onTimeout = onTimeout, slot = slot(caller, publishId, op.name),
            ) { work() }) {
                is BoundedResult.Done -> r.value
                BoundedResult.NoValue -> null
                is BoundedResult.Threw -> throw r.error
                else -> throw StagedPublish.Unknown("$op: ${r.javaClass.simpleName}")
            }
        }

        override fun create(name: String, mime: String): String? = bounded(FolderOp.create, CREATE_CAP_MS) {
            DocumentsContract.createDocument(context.contentResolver, parentUri(), mime, name)?.toString()
        }

        override fun write(uri: String): StagedPublish.Write {
            // One flag PER WRITE: an instance that writes twice never carries an earlier write's timeout into the next one.
            val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            return bounded(FolderOp.write, writeCapMs(src.length()), onTimeout = { timedOut.set(true) }) { copy(Uri.parse(uri), timedOut) } ?: StagedPublish.Write.FAILED
        }

        override fun writeRunning(publishId: String): Boolean =
            StagingRegister.Caller.entries.any { BoundedCall.isRunning(BoundedName.PUBLISH_FOLDER_STEP, slot(it, publishId, "write")) }

        override fun createRunning(publishId: String): Boolean =
            StagingRegister.Caller.entries.any { BoundedCall.isRunning(BoundedName.PUBLISH_FOLDER_STEP, slot(it, publishId, "create")) }

        override fun rename(uri: String, name: String): String? = bounded(FolderOp.rename, META_CAP_MS) {
            DocumentsContract.renameDocument(context.contentResolver, Uri.parse(uri), name)?.toString()
        }

        override fun query(uri: String): StagedPublish.Doc? = bounded(FolderOp.query, META_CAP_MS) { queryDoc(context, uri) ?: GONE }?.takeIf { it !== GONE }

        override fun contentKey(uri: String, size: Long): String? = bounded(FolderOp.key, META_CAP_MS) {
            FileFingerprint.of(context, Uri.parse(uri), size, 0L)?.contentKey()
        }

        private var listing: Map<String, String>? = null

        override fun findByName(name: String): String? {
            if (pathIds) {
                // By document id, as HideRecordings.findMarker does: the provider hides dot-files from listings.
                val direct = DocumentsContract.buildDocumentUriUsingTree(tree, "$folderId/$name").toString()
                return query(direct)?.takeIf { it.name == name }?.let { direct }
            }
            // Kotlin L3: ONE direct children query per publish (never findFile per child); a failure, an error or a still-loading
            // provider is UNKNOWN, never "not found".
            val names = listing ?: (bounded(FolderOp.list, META_CAP_MS) { listNames() } ?: throw StagedPublish.Unknown("list: no answer"))
                .also { listing = it }
            return names[name]
        }

        private fun listNames(): Map<String, String> {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folderId)
            val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val c = context.contentResolver.query(children, cols, null, null, null) ?: throw StagedPublish.Unknown("list: no cursor")
            return c.use {
                val extras = it.extras
                if (extras != null && (extras.containsKey(DocumentsContract.EXTRA_ERROR) || extras.containsKey(DocumentsContract.EXTRA_LOADING))) {
                    throw StagedPublish.Unknown("list: the provider is loading or failed")
                }
                // walk-filter: a lookup of OUR exact names (the hidden staging name, the target and its numbered names), never a catalogue
                buildMap { while (it.moveToNext()) { val n = it.getString(1) ?: continue; put(n, DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)).toString()) } }
            }
        }

        override fun delete(uri: String): Boolean = bounded(FolderOp.delete, META_CAP_MS) {
            DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(uri))
        } == true

        private fun parentUri(): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, folderId)

        /** Copies [src] in 64 KB chunks; [StagedPublish.Write.STOPPED] when [shouldStop] says a call started. */
        private fun copy(dest: Uri, timedOut: java.util.concurrent.atomic.AtomicBoolean): StagedPublish.Write {
            val out = context.contentResolver.openOutputStream(dest, "wt") ?: return StagedPublish.Write.FAILED
            val crashAt = if (crashMidCopy) src.length() / 2 else -1L
            val guard = StallGuard()
            return src.inputStream().use { input ->
                out.use { o ->
                    copyUnlessStopped(input, o, { shouldStop() || (timedOut.get() && guard.stalled()) }) { copied ->
                        guard.moved()
                        if (crashAt in 0..copied) { o.flush(); android.os.Process.killProcess(android.os.Process.myPid()) } // debug fault only
                    }
                }
            }
        }
    }

    /** No bytes for this long, after the write's bound gave up, ends the abandoned copy; a copy that keeps moving finishes (lows r2). */
    internal const val STALL_MS = 30_000L

    /** Measures the gap since the last chunk landed. A slow but moving provider never trips it; a hung one does. */
    internal class StallGuard(private val stallMs: Long = STALL_MS, private val clock: () -> Long = System::nanoTime) {
        private var last = clock()
        fun moved() { last = clock() }
        fun stalled(): Boolean = (clock() - last) / 1_000_000L >= stallMs
    }

    /**
     * Copies [input] to [out] in [CHUNK] pieces; [StagedPublish.Write.STOPPED] when [stop] says so (a call started, or the write's bound
     * timed out AND no bytes have moved for [STALL_MS]). [afterChunk] gets the running total.
     */
    internal fun copyUnlessStopped(input: java.io.InputStream, out: java.io.OutputStream, stop: () -> Boolean, afterChunk: (Long) -> Unit = {}): StagedPublish.Write {
        val buf = ByteArray(CHUNK)
        var copied = 0L
        var n = input.read(buf)
        while (n >= 0) { // ends at the source's end: bounded by its length
            if (stop()) return StagedPublish.Write.STOPPED
            out.write(buf, 0, n)
            copied += n
            afterChunk(copied)
            n = input.read(buf)
        }
        return StagedPublish.Write.OK
    }

    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
    private val GONE = StagedPublish.Doc("", null, -1L)

    /** One document's name, type and size; null when it is gone; throws when the provider cannot say. */
    fun queryDoc(context: Context, uri: String): StagedPublish.Doc? {
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
        )
        return try {
            val c = context.contentResolver.query(Uri.parse(uri), cols, null, null, null) ?: throw IllegalStateException("no cursor")
            c.use {
                if (!it.moveToFirst()) return null
                val size = if (it.isNull(2)) throw IllegalStateException("no size") else it.getLong(2)
                StagedPublish.Doc(it.getString(0).orEmpty(), it.getString(1), size)
            }
        } catch (e: FileNotFoundException) {
            null
        } catch (e: IllegalArgumentException) {
            if (com.baba.callvault.data.recordings.DeviceFolderRescan.isMissingFileReport(e)) null else throw e
        }
    }

    /** The content key of a private file, read locally (128 KB). */
    fun privateKey(file: File): String? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            FileFingerprint.compute(raf.length(), file.lastModified()) { offset, length ->
                val b = ByteArray(length)
                raf.seek(offset)
                raf.readFully(b)
                b
            }.contentKey()
        }
    }.getOrNull()

    /** The register over [StagedPublish.Reg]; [durable] as the caller's path allows. */
    fun reg(context: Context, durable: Boolean): StagedPublish.Reg {
        val register = StagingRegister.of(context)
        return object : StagedPublish.Reg {
            override fun put(row: StagingRegister.Row) = register.put(row, durable)
            override fun stage(publishId: String, uri: String) =
                register.update(publishId, durable) { it.copy(state = StagingRegister.State.STAGED, uri = uri) }
            override fun remove(publishId: String) = register.remove(publishId, durable)
            override fun removeUri(uri: String) = register.removeUri(uri, durable)
            override fun supersede(publishId: String) =
                register.update(publishId, durable) { it.copy(state = StagingRegister.State.SUPERSEDED) }
            override fun direct(publishId: String, uri: String) =
                register.update(publishId, durable) { it.copy(state = StagingRegister.State.DIRECT, uri = uri) }
            override fun all() = register.rowsOrNull()
        }
    }

    /**
     * Publishes [src] into [folderUri] as [fileName] through the hidden staging name. [durable]: the register's write is fsynced
     * inline only from a worker; the stop path passes false and the fsync follows on [NoteSync]. [shouldStop]: the repair, rescue
     * and waiting publisher stop for a call; a call-end publish never stops. Null when it did not reach the folder (the private copy
     * is kept by the caller). Never throws.
     */
    fun publish(
        context: Context, folderUri: Uri, fileName: String, mimeType: String, src: File, caller: StagingRegister.Caller, durable: Boolean,
        resume: PublishToken? = null, mergeInputs: List<String> = emptyList(),
        onCreated: (PublishToken) -> Unit = {}, onRenamed: (PublishToken) -> Unit = {},
        shouldStop: () -> Boolean = { false }, publishId: String? = null, privateKey: (() -> String?)? = null,
        deadlineElapsedMs: Long? = null, keyFailures: Int = 0, onKeyUnknown: () -> Unit = {}, crashMidCopy: Boolean = false,
    ): StagedPublish.Result? = runCatching {
        val owner = publishId ?: resume?.publishId ?: java.util.UUID.randomUUID().toString()
        // Round 3 (M1): a FRESH id per attempt keys the register row and the slots; the owner stays the token's and repair's key.
        val id = java.util.UUID.randomUUID().toString()
        fun record(s: SafeLine) = CallEndLog.record(context, s)
        val line: (SafeLine) -> Unit = ::record
        val faults = DebugFaults.current()
        val saf = safForTest ?: TreeSaf(context, folderUri, src, caller, id, shouldStop, deadlineElapsedMs, crashMidCopy, line)
        StagedPublish(saf, reg(context, durable), line) { faults.has(DebugFaults.Fault.G16_CRASH_AFTER_RENAME) }.publish(
            StagedPublish.Request(
                folder = folderUri.toString(), fileName = fileName, mime = mimeType, expectedSize = src.length(), privatePath = src.path,
                privateKey = privateKey ?: { privateKey(src) }, caller = caller, token = resume, nowMs = System.currentTimeMillis(),
                mergeInputs = mergeInputs, publishId = owner, attemptId = id, keyFailures = keyFailures, onKeyUnknown = onKeyUnknown,
                onCreated = onCreated, onRenamed = onRenamed,
            ),
        )
    }.onFailure { AppLogger.e(TAG, SafeLine.of(RescueLines.PUBLISH_FOLDER_FAILED, Arg.failure(it)).render()) }.getOrNull()

    /** The token in [noteOwner]'s note, if a publish of it was started before (a resume). */
    fun tokenOf(noteOwner: File): PublishToken? =
        WaitingNoteStore.read(noteOwner)?.let { PublishToken.from(StagingNote.fields(it)) }

    /** How many times a resume of [noteOwner] found the content key unreadable. */
    fun keyFailuresOf(noteOwner: File): Int =
        WaitingNoteStore.read(noteOwner)?.let { StagingNote.fields(it)[PublishToken.KEY_KEY_FAILURES]?.toIntOrNull() } ?: 0

    /** Counts one unreadable content key into [noteOwner]'s note. */
    fun countKeyFailure(noteOwner: File, durable: Boolean): () -> Unit = {
        WaitingNoteStore.updateFields(noteOwner, durable, mapOf(PublishToken.KEY_KEY_FAILURES to (keyFailuresOf(noteOwner) + 1).toString()))
    }

    /** Token callbacks that commit into [noteOwner]'s note through the store ([durable] as the caller's path allows). */
    fun noteCallbacks(noteOwner: File, durable: Boolean): (PublishToken) -> Unit = { token ->
        WaitingNoteStore.updateFields(noteOwner, durable, token.fields())
    }

    /** A staging-leftover adapter for one row's folder (the sweep). */
    fun sweepSaf(context: Context, folder: String, publishId: String, caller: StagingRegister.Caller, deadlineElapsedMs: Long): TreeSaf =
        TreeSaf(context, Uri.parse(folder), File(""), caller, publishId, deadlineElapsedMs = deadlineElapsedMs, log = { CallEndLog.record(context, it) })
}
