/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.core.net.toUri
import java.util.concurrent.ConcurrentHashMap

/**
 * G16-C test kit: a device recording folder that lists, sizes and DELETES its files ([Source]), and a `:drive` copier stand-in
 * ([Copier]) that lists a Drive folder, copies (adding the file to that folder) and answers MSG_VERIFY as told. Shared by the T4, T5
 * and catch-up tests so each runs the real [SyncSweepWorker] / [DriveCatchUpWorker] through their production wiring.
 */
object DriveSweepHarness {
    const val SOURCE = "com.baba.callvault.test.g16csource"
    const val DRIVE_AUTHORITY = "com.google.android.apps.docs.storage"
    val sourceTree: Uri = "content://$SOURCE/tree/root".toUri()
    val driveTree: Uri = "content://$DRIVE_AUTHORITY/tree/driveroot".toUri()

    /** The device folder: name -> size. Tests fill it; deletes remove from it. */
    val files: MutableMap<String, Long> = ConcurrentHashMap()
    val deleted: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    /** Row R44 (BabApps #381) knobs: provider calls by kind, names listed with no size, names listed as a directory, a folder that cannot be listed. */
    val childrenQueries = java.util.concurrent.atomic.AtomicInteger()
    val documentQueries = java.util.concurrent.atomic.AtomicInteger()
    val nullSizeNames: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    val dirNames: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    @Volatile var failChildren = false

    fun reset() {
        files.clear(); deleted.clear(); childrenQueries.set(0); documentQueries.set(0); nullSizeNames.clear(); dirNames.clear(); failChildren = false
    }

    fun deviceUri(name: String): Uri = DocumentsContract.buildDocumentUriUsingTree(sourceTree, name)
    fun driveUri(name: String): Uri = "content://$DRIVE_AUTHORITY/document/drive-$name".toUri()

    class Source : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            val cols = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val c = MatrixCursor(cols)
            if (uri.path!!.endsWith("/children")) {
                childrenQueries.incrementAndGet()
                if (failChildren) throw IllegalStateException("the provider cannot list the folder")
                files.keys.sorted().forEach { name -> c.addRow(cols.map { col -> value(col, name, inListing = true) }.toTypedArray()) }
            } else {
                val id = DocumentsContract.getDocumentId(uri)
                if (id != "root") documentQueries.incrementAndGet()
                if (id == "root") c.addRow(cols.map { col -> rootValue(col) }.toTypedArray())
                else if (id in files) c.addRow(cols.map { col -> value(col, id) }.toTypedArray())
            }
            return c
        }
        private fun value(col: String, name: String, inListing: Boolean = false): Any? = when (col) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> name
            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> name
            DocumentsContract.Document.COLUMN_SIZE -> if (inListing && name in nullSizeNames) null else files[name]
            DocumentsContract.Document.COLUMN_MIME_TYPE -> if (name in dirNames) DocumentsContract.Document.MIME_TYPE_DIR else "audio/ogg"
            DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 1_000L
            DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_SUPPORTS_DELETE
            else -> null
        }
        private fun rootValue(col: String): Any? = when (col) {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> "root"
            DocumentsContract.Document.COLUMN_MIME_TYPE -> DocumentsContract.Document.MIME_TYPE_DIR
            DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
            else -> null
        }
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
            if (method == "android:deleteDocument") {
                @Suppress("DEPRECATION")
                val uri = extras?.getParcelable<Uri>("uri") ?: return null
                val id = DocumentsContract.getDocumentId(uri)
                if (files.remove(id) != null) deleted += id
                return Bundle()
            }
            return null
        }
        override fun getType(uri: Uri): String? = "audio/ogg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    /** The `:drive` copier: [drive] is the Drive folder (name -> size); copies succeed unless [copyFails]; verify answers [verify]. */
    class Copier(
        val drive: MutableMap<String, Long> = LinkedHashMap(),
        var copyFails: Boolean = false,
        var verify: (String) -> DriveCopyProtocol.Verify = { DriveCopyProtocol.Verify.VERIFIED },
    ) : DriveCopier {
        val copies = ArrayList<String>()
        val copyRequests = ArrayList<DriveCopyProtocol.Request>()
        /** A Drive listing that lies (round 2, C1): a copy that looks the name up, or names an existing copy, is told "already there". */
        var lyingEntry = false
        val verifies = ArrayList<String>()
        var lists = 0
        override val where = "test copier"
        override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome = when (what) {
            DriveCopyProtocol.MSG_LIST -> {
                lists++
                val names = drive.keys.toList()
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.listReply(DriveCopyProtocol.Listing(names, names.map(::driveUri), names.map { drive.getValue(it) })))
            }
            DriveCopyProtocol.MSG_COPY -> {
                val r = DriveCopyProtocol.readCopyRequest(data)!!
                copies += r.name
                copyRequests += r
                if (lyingEntry && (r.lookup || r.existing != null)) {
                    DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.AlreadyPresent(driveUri(r.name)), CopyTimings(), r.sourceSize, r.name))
                } else if (copyFails) {
                    DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.Failed("test"), CopyTimings(), -1L, r.name))
                } else {
                    drive[r.name] = r.sourceSize
                    DriveCopyClient.Outcome.Reply(DriveCopyProtocol.copyReply(SafHelper.CopyResult.Copied(driveUri(r.name), r.sourceSize), CopyTimings(), r.sourceSize, r.name))
                }
            }
            DriveCopyProtocol.MSG_VERIFY -> {
                val r = DriveCopyProtocol.readVerifyRequest(data)!!
                val name = drive.keys.firstOrNull { driveUri(it) == r.uri } ?: "?"
                verifies += name
                DriveCopyClient.Outcome.Reply(DriveCopyProtocol.verifyReply(verify(name), bytesRead = r.expectedSize, ms = 1L))
            }
            else -> DriveCopyClient.Outcome.Died
        }
        override fun close() = Unit
    }
}
