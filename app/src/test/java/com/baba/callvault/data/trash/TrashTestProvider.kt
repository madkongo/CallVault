/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

/**
 * A storage provider with real folders, for the trash tests (#539 part A). Document ids are paths: "dev/name.ogg",
 * "dev/.CallVault trash/name.ogg". Two roots: "dev" (the phone folder) and "drive". It answers what AOSP's DocumentsProvider
 * answers: a document query, a children query, and the delete, move and create calls. Every refusal is scripted.
 */
class TrashTestProvider : ContentProvider() {
    override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
        val id = DocumentsContract.getDocumentId(uri)
        val file = audio[id] ?: throw java.io.FileNotFoundException(id)
        return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        queries += uri.toString()
        val cols = projection ?: arrayOf(Document.COLUMN_DOCUMENT_ID)
        val c = MatrixCursor(cols)
        val id = DocumentsContract.getDocumentId(uri)
        if (uri.path!!.endsWith("/children")) {
            if (id in failChildren) throw IllegalStateException("provider glitch")
            (files.keys + dirs).filter { parentOf(it) == id }.forEach { child -> c.addRow(cols.map { value(it, child) }.toTypedArray()) }
            return c
        }
        if (id in failQuery) throw IllegalStateException("provider glitch")
        if (id in files || id in dirs) c.addRow(cols.map { value(it, id) }.toTypedArray())
        return c
    }

    private fun value(col: String, id: String): Any? = when (col) {
        Document.COLUMN_DOCUMENT_ID -> id
        Document.COLUMN_DISPLAY_NAME -> id.substringAfterLast('/')
        Document.COLUMN_SIZE -> files[id]?.size ?: 0L
        Document.COLUMN_LAST_MODIFIED -> files[id]?.modified ?: 0L
        Document.COLUMN_MIME_TYPE -> if (id in dirs) Document.MIME_TYPE_DIR else "audio/ogg"
        Document.COLUMN_FLAGS -> {
            var f = Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
            if (id.substringBefore('/') !in noMoveRoots) f = f or Document.FLAG_SUPPORTS_MOVE
            if (id in dirs) f = f or Document.FLAG_DIR_SUPPORTS_CREATE
            f
        }
        else -> null
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uri = extras!!.getParcelable<Uri>(EXTRA_URI)!!
        val id = DocumentsContract.getDocumentId(uri)
        val out = Bundle()
        when (method) {
            "android:deleteDocument" -> {
                deletes += id
                onDelete?.invoke(id)
                if (id in refuseDelete) throw SecurityException("refused")
                files.remove(id)
            }
            "android:moveDocument" -> {
                val target = DocumentsContract.getDocumentId(extras.getParcelable<Uri>("android.content.extra.TARGET_URI")!!)
                if (id in refuseMove || id.substringBefore('/') in noMoveRoots) throw UnsupportedOperationException("Move not supported")
                val file = files.remove(id) ?: throw java.io.FileNotFoundException("no such document")
                val newId = "$target/${id.substringAfterLast('/')}"
                files[newId] = file
                onMove?.invoke(id)
                // The rename happened but its answer is lost (a provider process that died after it, a bound that ran out).
                if (id in moveThenFail) { moves += id to newId; throw IllegalStateException("provider died after the move") }
                moves += id to newId
                out.putParcelable(EXTRA_URI, DocumentsContract.buildDocumentUriUsingTree(uri, newId))
            }
            "android:createDocument" -> {
                if (id in refuseCreate) throw IllegalStateException("read-only")
                val name = extras.getString(Document.COLUMN_DISPLAY_NAME)!!
                val mime = extras.getString(Document.COLUMN_MIME_TYPE)
                val newId = "$id/$name"
                if (mime == Document.MIME_TYPE_DIR) dirs += newId else files[newId] = Doc(0L, 0L)
                out.putParcelable(EXTRA_URI, DocumentsContract.buildDocumentUriUsingTree(uri, newId))
            }
        }
        return out
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    data class Doc(val size: Long, val modified: Long)

    companion object {
        const val AUTHORITY = "trash.test"
        /** DocumentsContract.EXTRA_URI, hidden in the SDK. */
        private const val EXTRA_URI = "uri"
        val files = linkedMapOf<String, Doc>()
        val dirs = linkedSetOf("dev", "drive")
        val failQuery = mutableSetOf<String>()
        val failChildren = mutableSetOf<String>()
        val refuseDelete = mutableSetOf<String>()
        val refuseMove = mutableSetOf<String>()
        val refuseCreate = mutableSetOf<String>()
        val noMoveRoots = mutableSetOf<String>()
        /** Moves these documents, then throws: the move landed and the caller cannot tell. */
        val moveThenFail = mutableSetOf<String>()
        val deletes = mutableListOf<String>()
        val moves = mutableListOf<Pair<String, String>>()
        /** Every query the provider answered (a text-only act must make none). */
        val queries = mutableListOf<String>()
        /** Runs inside a delete call, before the document goes: a test acts "in the gap" between the empty's two locked steps. */
        var onDelete: ((String) -> Unit)? = null
        /** Runs right after a move lands (before its answer): a test changes the world in that instant. */
        var onMove: ((String) -> Unit)? = null

        fun parentOf(id: String): String? = id.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }

        fun tree(root: String): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, root)

        fun uri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree(id.substringBefore('/')), id)

        val audio = mutableMapOf<String, java.io.File>()
        fun reset() {
            audio.clear()
            files.clear(); dirs.clear(); dirs += listOf("dev", "drive"); failQuery.clear(); failChildren.clear(); refuseDelete.clear()
            refuseMove.clear(); refuseCreate.clear(); noMoveRoots.clear(); moveThenFail.clear(); deletes.clear(); moves.clear(); queries.clear(); onDelete = null; onMove = null
            com.baba.callvault.system.storage.DocumentProbe.networkValidated = { true }
        }
    }
}
