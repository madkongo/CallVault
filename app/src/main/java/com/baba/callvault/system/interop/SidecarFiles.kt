/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.baba.callvault.system.storage.SafHelper

/**
 * The provider calls the transcript sidecar makes (G11-A, N2-108), apart from its rules so the rules can be tested.
 *
 * Every answer is tri-state where it matters: [list] returns null when the folder could not be listed (a throw, no cursor, a
 * folder still loading), never an empty map, because "no file" decides whether a deleted text stays in a `.md` (R2-M4).
 * `DocumentFile.listFiles()` is not used: it answers an empty array on any provider error.
 */
internal interface SidecarFiles {
    /** The folder's files by name, or null when the listing failed. */
    fun list(context: Context, folder: Uri): Map<String, Uri>?

    /** A new empty document in [folder], or null when the provider refused. */
    fun create(context: Context, folder: Uri, mimeType: String, name: String): Uri?

    /** Overwrites [uri] in place ("wt"). False when it could not be opened or written. */
    fun write(context: Context, uri: Uri, bytes: ByteArray): Boolean

    /** Deletes [uri]. False when the provider refused or threw. */
    fun delete(context: Context, uri: Uri): Boolean

    /** The real provider calls. */
    object Saf : SidecarFiles {
        override fun list(context: Context, folder: Uri): Map<String, Uri>? {
            val listing = SafHelper.listChildren(context, folder) ?: return null
            return listing.names.indices.associate { listing.names[it] to listing.uris[it] }
        }

        override fun create(context: Context, folder: Uri, mimeType: String, name: String): Uri? = runCatching {
            val parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
            DocumentsContract.createDocument(context.contentResolver, parent, mimeType, name)
        }.getOrNull()

        override fun write(context: Context, uri: Uri, bytes: ByteArray): Boolean = runCatching {
            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } != null
        }.getOrDefault(false)

        override fun delete(context: Context, uri: Uri): Boolean =
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)
    }
}
