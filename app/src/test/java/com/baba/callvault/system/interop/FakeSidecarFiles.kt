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

/** In-memory folders for the sidecar rules: each folder's files by name, and each file's text. Only the provider is faked. */
internal class FakeSidecarFiles : SidecarFiles {
    val folders = HashMap<Uri, MutableMap<String, Uri>>()
    val texts = HashMap<Uri, String>()
    val unlistable = HashSet<Uri>()
    var refuseDelete = false
    var creates = 0
    var listings = 0
    var listThread: Thread? = null

    fun put(folder: Uri, name: String, text: String): Uri {
        val uri = Uri.parse("$folder/doc/$name")
        folders.getOrPut(folder) { HashMap() }[name] = uri
        texts[uri] = text
        return uri
    }

    fun textOf(folder: Uri, name: String): String? = folders[folder]?.get(name)?.let { texts[it] }

    override fun list(context: Context, folder: Uri): Map<String, Uri>? {
        listings++
        listThread = Thread.currentThread()
        if (folder in unlistable) return null
        return HashMap(folders[folder].orEmpty())
    }

    override fun create(context: Context, folder: Uri, mimeType: String, name: String): Uri {
        creates++
        return put(folder, name, "")
    }

    override fun write(context: Context, uri: Uri, bytes: ByteArray): Boolean {
        texts[uri] = String(bytes)
        return true
    }

    override fun delete(context: Context, uri: Uri): Boolean {
        if (refuseDelete) return false
        texts.remove(uri)
        folders.values.forEach { files -> files.entries.removeAll { it.value == uri } }
        return true
    }
}
