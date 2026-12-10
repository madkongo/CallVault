/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract

/**
 * Two storage roots ("dev" and "drive") over one in-memory file table, for the delete and rename tests. A document id in [refuse]
 * ("drive/<name>") cannot be deleted; one in [refuseRename] cannot be renamed. The document id of a file is "<root>/<name>".
 */
class TwoFoldersProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val cols = projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val c = MatrixCursor(cols)
        fun row(id: String, name: String) = c.addRow(cols.map { col -> value(col, id, name) }.toTypedArray())
        if (uri.path!!.endsWith("/children")) {
            childrenQueries++
            val root = DocumentsContract.getDocumentId(uri).substringBefore('/')
            failChildren[root]?.let { throw it() }
            if (root in loadingChildren) return c.apply { extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) } }
            if (root in goneRoots || root in noRootFnfRoots) return null // DocumentsProvider.query turns the folder's FileNotFoundException into no cursor
            // A document that answers "not found" is not listed either: the fake stays one consistent world (BabApps #557).
            files.filter { it.startsWith("$root/") && it !in notFoundThrows }.forEach { row(it, it.substringAfter('/')) }
        } else {
            val id = DocumentsContract.getDocumentId(uri)
            val root = id.substringBefore('/')
            if (root in noRootFnfRoots) throw java.io.FileNotFoundException("No root for 1234-5678") // a card that is not mounted
            if (root in goneRoots) {
                if (id == root) return null // the tree document itself: no cursor, as AOSP answers a missing folder
                throw IllegalArgumentException(goneRootMessage(id)) // enforceTree: the PARENT is the missing file
            }
            if (id in failQuery) throw IllegalStateException("provider glitch")
            if (id in notFoundThrows) throw java.io.FileNotFoundException("no such document")
            if (id in missingFileIae) throw IllegalArgumentException(missingFileMessage(id))
            if (id in noRootIae) throw IllegalArgumentException(noRootMessage(id))
            if (id in securityQuery) throw SecurityException("Permission Denial: no grant for this tree")
            if (id in files) row(id, id.substringAfter('/'))
            // A missing document asked for outside a tree: AOSP's DocumentsProvider.query turns the FileNotFoundException into no cursor.
            else if (!uri.path!!.contains("/tree/") && id !in loadingEmpty && id !in errorEmpty) return null
            if (id in loadingEmpty) c.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
            if (id in errorEmpty) c.extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "provider error") }
        }
        return c
    }

    private fun value(col: String, id: String, name: String): Any? = when (col) {
        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> id
        DocumentsContract.Document.COLUMN_DISPLAY_NAME -> name
        DocumentsContract.Document.COLUMN_SIZE -> 100L
        DocumentsContract.Document.COLUMN_MIME_TYPE -> "audio/ogg"
        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 1_000L
        DocumentsContract.Document.COLUMN_FLAGS -> DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME
        else -> null
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uri = extras?.getParcelable<Uri>("uri")
        when (method) {
            "android:deleteDocument" -> {
                val id = DocumentsContract.getDocumentId(uri!!)
                onDelete?.invoke(id)
                if (id in refuse) throw SecurityException("refused") else files.remove(id)
            }
            "android:renameDocument" -> {
                val id = DocumentsContract.getDocumentId(uri!!)
                if (id in refuseRename) throw SecurityException("refused")
                val root = id.substringBefore('/')
                val newName = extras.getString(DocumentsContract.Document.COLUMN_DISPLAY_NAME)!!
                files.remove(id)
                files += "$root/$newName"
                return Bundle().apply { putParcelable("uri", Uri.parse("content://${uri.authority}/tree/$root/document/$root%2F$newName")) }
            }
        }
        return Bundle()
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        val files = linkedSetOf<String>()
        val refuse = mutableSetOf<String>()
        val refuseRename = mutableSetOf<String>()
        /** Document ids whose single-document query throws a provider error / FileNotFoundException. */
        val failQuery = mutableSetOf<String>()
        val notFoundThrows = mutableSetOf<String>()
        /** Document ids answered with an empty cursor that carries EXTRA_LOADING / EXTRA_ERROR. */
        val loadingEmpty = mutableSetOf<String>()
        val errorEmpty = mutableSetOf<String>()
        /** Document ids whose query throws Android's own missing-file IllegalArgumentException (ExternalStorageProvider.isChildDocument). */
        val missingFileIae = mutableSetOf<String>()
        /** Document ids whose query throws the IllegalArgumentException of a volume that is not mounted (an SD card removed). */
        val noRootIae = mutableSetOf<String>()
        /** Document ids whose query throws a SecurityException (a lost grant). */
        val securityQuery = mutableSetOf<String>()
        /** Roots whose children query throws the given exception. */
        val failChildren = mutableMapOf<String, () -> Exception>()

        /** The message as AOSP's FileSystemProvider.isChildDocument writes it (seen on an OP9, Android 14), cause folded into the text. */
        fun missingFileMessage(id: String) =
            "Failed to determine if $id is child of ${id.substringBefore('/')}: java.io.FileNotFoundException: Missing file for $id at /storage/emulated/0/$id"

        /** Roots whose folder was deleted (in a file manager): AOSP's words name the folder, not the file, as the missing one. */
        val goneRoots = mutableSetOf<String>()
        /** Roots on a volume that is not mounted, answered with a RAW FileNotFoundException "No root for …" (round 3). */
        val noRootFnfRoots = mutableSetOf<String>()
        /** Roots whose children query answers a partial cursor flagged EXTRA_LOADING (a cloud folder still loading). */
        val loadingChildren = mutableSetOf<String>()
        var goneRootWords = "Missing file for %s at /storage/emulated/0/%s"

        fun goneRootMessage(id: String): String {
            val root = id.substringBefore('/')
            return "Failed to determine if $id is child of $root: java.io.FileNotFoundException: " + goneRootWords.format(root, root)
        }

        fun noRootMessage(id: String) =
            "Failed to determine if $id is child of ${id.substringBefore('/')}: java.io.FileNotFoundException: No root for 1234-5678"

        var childrenQueries = 0
        var onDelete: ((String) -> Unit)? = null
        fun reset() { files.clear(); refuse.clear(); refuseRename.clear(); failQuery.clear(); notFoundThrows.clear(); loadingEmpty.clear(); errorEmpty.clear(); missingFileIae.clear(); noRootIae.clear(); securityQuery.clear(); failChildren.clear(); goneRoots.clear(); noRootFnfRoots.clear(); loadingChildren.clear(); goneRootWords = "Missing file for %s at /storage/emulated/0/%s"; com.baba.callvault.system.storage.DocumentProbe.networkValidated = { true }; childrenQueries = 0; onDelete = null }
    }
}
