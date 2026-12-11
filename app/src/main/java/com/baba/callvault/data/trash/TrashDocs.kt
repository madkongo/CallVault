/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe

/**
 * The provider reads the trash needs (#539 part A), every one bounded by [DocumentProbe.bounded], so a hung provider is UNKNOWN and
 * never holds the delete lock past the probe's bound. Unknown is never "gone": a caller keeps everything on [Meta.Unknown].
 */
internal object TrashDocs {

    /** What one document is now. [Present] carries its identity; [Missing] is the provider's own "no such document". */
    sealed interface Meta {
        data class Present(val name: String?, val size: Long, val modified: Long, val supportsMove: Boolean, val isDir: Boolean) : Meta
        data object Missing : Meta
        data object Unknown : Meta
    }

    /** One folder's children by name. Null = not listed (unknown); never an empty folder. */
    class Children(val byName: Map<String, Uri>)

    private val META_COLUMNS = arrayOf(
        Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_MIME_TYPE,
    )

    /** The document at [uri]: MISSING only on the probe's own proof (no row, or FileNotFoundException); any doubt is UNKNOWN. */
    fun meta(context: Context, uri: Uri): Meta {
        val probe = DocumentProbe.probe(context, uri)
        return when (probe.state) {
            DocState.MISSING -> Meta.Missing
            DocState.UNKNOWN -> Meta.Unknown
            DocState.PRESENT -> readMeta(context, uri)
        }
    }

    private fun readMeta(context: Context, uri: Uri): Meta =
        when (val r = DocumentProbe.bounded(context, uri.authority.orEmpty()) { signal ->
            context.contentResolver.query(uri, META_COLUMNS, null, null, null, signal)?.use { c ->
                if (!c.moveToFirst()) null
                else {
                    val flags = c.getInt(3)
                    Meta.Present(
                        name = c.getString(0), size = if (c.isNull(1)) -1L else c.getLong(1), modified = if (c.isNull(2)) -1L else c.getLong(2),
                        supportsMove = flags and Document.FLAG_SUPPORTS_MOVE != 0, isDir = c.getString(4) == Document.MIME_TYPE_DIR,
                    )
                }
            }
        }) {
            is DocumentProbe.Bounded.Value -> r.value ?: Meta.Unknown // a row a moment ago and none now: not a proof of anything
            is DocumentProbe.Bounded.Failed -> Meta.Unknown
        }

    /** The children of the folder document [folderUri] (a tree-based document URI), bounded. Null when not listed in full. */
    // walk-filter: an exact-name lookup, not a recording walk. Callers look up one known name (the hidden ".CallVault trash"
    // folder in the root, or a file they moved into it), so isNeverARecording would hide exactly the names they ask for.
    fun children(context: Context, folderUri: Uri): Children? {
        val docId = runCatching { DocumentsContract.getDocumentId(folderUri) }.getOrNull() ?: return null
        val childrenUri = runCatching { DocumentsContract.buildChildDocumentsUriUsingTree(folderUri, docId) }.getOrNull() ?: return null
        val r = DocumentProbe.bounded(context, folderUri.authority.orEmpty()) { signal ->
            context.contentResolver.query(childrenUri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null, signal)?.use { c ->
                val extras = c.extras
                // A folder still loading or flagged with an error is partial: unknown, never "these are all".
                if (extras != null && (extras.getBoolean(DocumentsContract.EXTRA_LOADING, false) || extras.getString(DocumentsContract.EXTRA_ERROR) != null)) null
                else buildMap<String, Uri> {
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val name = c.getString(1) ?: continue
                        put(name, DocumentsContract.buildDocumentUriUsingTree(folderUri, id))
                    }
                }
            }
        }
        return (r as? DocumentProbe.Bounded.Value)?.value?.let { Children(it) }
    }

    /** The root document of the tree [uri] belongs to (the device folder itself), or null when [uri] is not a tree URI. */
    fun treeRoot(uri: Uri): Uri? = runCatching {
        DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
    }.getOrNull()

    /** Whether [uri]'s tree is still granted to the app (one binder read, no provider I/O). F9: a lost grant is "can't reach". */
    fun holdsGrant(context: Context, uri: Uri): Boolean {
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return false
        return runCatching {
            context.contentResolver.persistedUriPermissions.any {
                it.isWritePermission && it.uri.authority == uri.authority && runCatching { DocumentsContract.getTreeDocumentId(it.uri) }.getOrNull() == treeId
            }
        }.getOrDefault(false)
    }
}
