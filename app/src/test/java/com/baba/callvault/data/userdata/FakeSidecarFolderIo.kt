/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.net.Uri
import com.baba.callvault.system.storage.DriveCopyProtocol

/** An in-memory folder tree for the sidecar tests: folders are URI strings, files are names with text. */
class FakeSidecarFolderIo : SidecarFolderIo {
    /** folder uri text -> (name -> text). A null text is a file that cannot be read. */
    val folders = linkedMapOf<String, LinkedHashMap<String, String?>>()
    var failList = false
    var failWrite = false
    var failRename = false
    var failDelete = false
    var listCalls = 0
    var reads = 0

    private var clock = 1L
    private val stamps = HashMap<String, Long>()

    fun put(folder: String, name: String, text: String? = "") {
        folders.getOrPut(folder) { linkedMapOf() }[name] = text
        stamps["$folder|$name"] = ++clock
    }

    fun text(folder: String, name: String): String? = folders[folder]?.get(name)

    fun names(folder: String): List<String> = folders[folder]?.keys?.toList().orEmpty()

    private fun uriOf(folder: String, name: String) = Uri.parse("$folder/document/" + Uri.encode(name))

    private fun split(uri: Uri): Pair<String, String> {
        val s = uri.toString()
        return s.substringBefore("/document/") to Uri.decode(s.substringAfter("/document/"))
    }

    override fun list(folder: Uri): DriveCopyProtocol.Listing? {
        listCalls++
        if (failList) return null
        val files = folders.getOrPut(folder.toString()) { linkedMapOf() }
        return DriveCopyProtocol.Listing(files.keys.toList(), files.keys.map { uriOf(folder.toString(), it) }, files.values.map { (it?.length ?: 0).toLong() }, files.keys.map { stamps["$folder|$it"] ?: 1L })
    }

    override fun read(uri: Uri): String? {
        reads++
        val (folder, name) = split(uri)
        return folders[folder]?.get(name)
    }

    override fun write(folder: Uri, name: String, existing: Uri?, text: String): Boolean {
        if (failWrite) return false
        val target = existing?.let { split(it).second } ?: name
        folders.getOrPut(folder.toString()) { linkedMapOf() }[target] = text
        stamps["$folder|$target"] = ++clock
        return true
    }

    override fun delete(uri: Uri): Boolean {
        if (failDelete) return false
        val (folder, name) = split(uri)
        return folders[folder]?.remove(name) != null || true
    }

    override fun rename(uri: Uri, newName: String): Boolean {
        if (failRename) return false
        val (folder, name) = split(uri)
        val files = folders[folder] ?: return false
        if (name !in files || newName in files) return false
        val text = files.remove(name)
        files[newName] = text
        stamps["$folder|$newName"] = ++clock
        return true
    }
}
