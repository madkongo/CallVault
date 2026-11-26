/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.userdata

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.utils.AppLogger

/**
 * The storage operations the user-data sidecars need, behind a seam so the rules can be tested without a SAF provider.
 * Every function is blocking IO and never throws.
 */
interface SidecarFolderIo {

    /** The folder's children in one query, or null when it cannot be listed or the provider is still loading it. */
    fun list(folder: Uri): DriveCopyProtocol.Listing?

    /** The file's text, or null on any IO error. */
    fun read(uri: Uri): String?

    /** Writes [text] into the existing document [existing] (truncating it, no window with no file), or creates [name] in [folder]. */
    fun write(folder: Uri, name: String, existing: Uri?, text: String): Boolean

    fun delete(uri: Uri): Boolean

    /** Renames the document at [uri] to [newName]; false when the provider refuses. */
    fun rename(uri: Uri, newName: String): Boolean
}

/** The real thing, over the Storage Access Framework. */
class SafSidecarFolderIo(private val context: Context) : SidecarFolderIo {

    override fun list(folder: Uri): DriveCopyProtocol.Listing? = SafHelper.listChildren(context, folder)

    override fun read(uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
    }.onFailure { AppLogger.w(TAG, "Could not read a sidecar: ${it.javaClass.simpleName}") }.getOrNull()

    override fun write(folder: Uri, name: String, existing: Uri?, text: String): Boolean = runCatching {
        val target = existing ?: DocumentFile.fromTreeUri(context, folder)?.createFile(MIME_JSON, name)?.uri
            ?: error("could not create the sidecar")
        // "wt" truncates in place: the file is never missing, and a torn write reads as unreadable (which protects).
        val out = context.contentResolver.openOutputStream(target, "wt") ?: error("could not open the sidecar")
        out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        true
    }.onFailure { AppLogger.w(TAG, "Could not write a sidecar: ${it.javaClass.simpleName}") }.getOrDefault(false)

    override fun delete(uri: Uri): Boolean = runCatching {
        val doc = DocumentFile.fromSingleUri(context, uri)
        doc != null && doc.isFile && doc.delete()
    }.getOrDefault(false)

    override fun rename(uri: Uri, newName: String): Boolean = runCatching {
        // null means the document kept its URI; the rename still happened (as in RecordingSidecars.renameFor).
        DocumentsContract.renameDocument(context.contentResolver, uri, newName)
        true
    }.getOrDefault(false)

    private companion object {
        const val TAG = "CV:UserSidecar"
        const val MIME_JSON = "application/json"
    }
}
