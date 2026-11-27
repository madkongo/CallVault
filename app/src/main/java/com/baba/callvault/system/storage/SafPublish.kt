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
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.recordings.FileFingerprint
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile

/**
 * The folder side of [StagedPublish] over SAF (G16 §2.4): every publish of a staged recording into the user's folder goes through
 * [publish]. A query that the provider answers with "not found" (FileNotFoundException, zero rows, or ExternalStorageProvider's
 * IllegalArgumentException carrying it) is "gone"; any other failure is UNKNOWN and is thrown, never read as "gone" (checklist 1).
 */
object SafPublish {

    private const val TAG = "CV:SafPublish"

    /** The folder adapter for one tree, writing [src]. */
    class TreeSaf(private val context: Context, private val tree: Uri, private val src: File) : StagedPublish.Saf {
        private val folderId: String = runCatching { DocumentsContract.getDocumentId(tree) }
            .getOrElse { DocumentsContract.getTreeDocumentId(tree) }

        /** Ids that are `<root>:<path>` (ExternalStorageProvider): a child's id is the parent's plus `/name`. */
        private val pathIds: Boolean = folderId.contains(':')

        override fun create(name: String, mime: String): String? =
            DocumentFile.fromTreeUri(context, tree)?.createFile(mime, name)?.uri?.toString()

        override fun write(uri: String): Boolean = SafHelper.writeStagedFileToUri(context, src, Uri.parse(uri))

        override fun rename(uri: String, name: String): String? =
            DocumentsContract.renameDocument(context.contentResolver, Uri.parse(uri), name)?.toString()

        override fun query(uri: String): StagedPublish.Doc? = queryDoc(context, uri)

        override fun contentKey(uri: String, size: Long): String? =
            FileFingerprint.of(context, Uri.parse(uri), size, 0L)?.contentKey()

        override fun findByName(name: String): String? = find(name)

        fun find(name: String): String? {
            if (pathIds) {
                // By document id, as HideRecordings.findMarker does: the provider hides dot-files from listings.
                val direct = DocumentsContract.buildDocumentUriUsingTree(tree, "$folderId/$name").toString()
                return direct.takeIf { queryDoc(context, it)?.name == name }
            }
            // A provider whose ids are not paths: a listing is the only way (it shows dot-files or not, as it likes).
            return DocumentFile.fromTreeUri(context, tree)?.findFile(name)?.uri?.toString()
        }

        override fun delete(uri: String): Boolean = DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(uri))
    }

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

    /**
     * Publishes [src] into [folderUri] as [fileName] through the hidden staging name. [durable]: the register's write is fsynced
     * inline only from a worker; the stop path passes false and the fsync follows on [NoteSync]. Null when it did not reach the
     * folder (the private copy is kept by the caller). Never throws.
     */
    fun publish(
        context: Context, folderUri: Uri, fileName: String, mimeType: String, src: File, caller: StagingRegister.Caller, durable: Boolean,
        resume: PublishToken? = null, mergeInputs: List<String> = emptyList(),
        onCreated: (PublishToken) -> Unit = {}, onRenamed: (PublishToken) -> Unit = {},
    ): StagedPublish.Result? = runCatching {
        val register = StagingRegister.of(context)
        val reg = object : StagedPublish.Reg {
            override fun add(row: StagingRegister.Row) = register.add(row, durable)
            override fun remove(uri: String) = register.remove(uri, durable)
            override fun find(uri: String) = register.find(uri)
        }
        val faults = DebugFaults.current()
        val publisher = StagedPublish(TreeSaf(context, folderUri, src), reg, { CallEndLog.record(context, it) }) {
            faults.has(DebugFaults.Fault.G16_CRASH_AFTER_RENAME)
        }
        publisher.publish(
            StagedPublish.Request(
                folder = folderUri.toString(), fileName = fileName, mime = mimeType, expectedSize = src.length(), privatePath = src.path,
                privateKey = { privateKey(src) }, caller = caller, token = resume, nowMs = System.currentTimeMillis(),
                mergeInputs = mergeInputs, onCreated = onCreated, onRenamed = onRenamed,
            ),
        )
    }.onFailure { AppLogger.e(TAG, "Publishing into the folder failed; the private copy is kept: ${it.javaClass.simpleName}") }.getOrNull()

    /** The token in [noteOwner]'s note, if a publish of it was started before (a resume). */
    fun tokenOf(noteOwner: File): PublishToken? =
        WaitingNoteStore.read(noteOwner)?.let { PublishToken.from(StagingNote.fields(it)) }

    /** Token callbacks that commit into [noteOwner]'s note through the store ([durable] as the caller's path allows). */
    fun noteCallbacks(noteOwner: File, durable: Boolean): (PublishToken) -> Unit = { token ->
        WaitingNoteStore.updateFields(noteOwner, durable, token.fields())
    }
}
