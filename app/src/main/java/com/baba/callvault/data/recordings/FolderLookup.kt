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
import android.provider.DocumentsContract

/**
 * Looks up ONE file by name in a storage folder with a single child-listing query, for the unstar check (BabApps #426).
 *
 * [UntrackedRecordings.find] enumerates both folders with several provider calls per file; asking it on every star tap
 * would be slow. This reads only the two columns it needs and filters by name in code, because many SAF providers
 * ignore a selection argument.
 */
object FolderLookup {

    /** The last-modified of the file named [displayName] among [rows] (name to last-modified), or null when absent. Exact match. */
    fun pickModified(rows: Iterable<Pair<String, Long>>, displayName: String): Long? =
        rows.firstOrNull { it.first == displayName }?.second

    /**
     * The file's own last-modified in [folderUri] (0 when the provider gives none), or null when the folder holds no such
     * file. Throws when the folder cannot be read, so the caller can treat it as unknown rather than as "absent".
     */
    fun lastModifiedOf(context: Context, folderUri: Uri, displayName: String): Long? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folderUri, DocumentsContract.getTreeDocumentId(folderUri))
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        val cursor = context.contentResolver.query(children, projection, null, null, null)
            ?: throw IllegalStateException("The folder query returned no cursor")
        cursor.use {
            val rows = ArrayList<Pair<String, Long>>()
            while (it.moveToNext()) {
                val name = it.getString(0) ?: continue
                rows += name to (if (it.isNull(1)) 0L else it.getLong(1))
            }
            return pickModified(rows, displayName)
        }
    }
}
