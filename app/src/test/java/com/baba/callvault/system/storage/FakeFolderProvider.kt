/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

/**
 * A folder provider for the publish and leftover tests, shaped like the real ones:
 * - [hidesDotFiles]: listings leave dot-files out, as ExternalStorageProvider does (HideRecordings.kt, measured on the OP9); a
 *   lookup by document id still finds them;
 * - [pathIds]: a rename changes the document's URI (ids are paths), so the old URI stops resolving; otherwise ids are stable;
 * - a clash gets "name (1).ext", as providers number one.
 */
class FakeFolderProvider(
    private val content: ByteArray,
    val hidesDotFiles: Boolean = true,
    val pathIds: Boolean = true,
) : StagedPublish.Saf {
    data class Doc(var name: String, val mime: String, var bytes: ByteArray, var reportedMime: String? = null)

    val docs = LinkedHashMap<String, Doc>()
    val deleted = ArrayList<String>()
    private var next = 0

    var refuseHiddenCreate = false
    var refuseRename = false
    var renameThenThrow = false
    var failWrite = false
    var queryThrows = false
    var keyUnreadable = false
    var mimeAfterRename: String? = null

    private fun uriFor(name: String) = if (pathIds) "content://tree/doc/$name#${next++}" else "content://tree/id/${next++}"

    private fun numbered(name: String): String {
        if (docs.values.none { it.name == name }) return name
        return WaitingPublisher.candidates(name).first { c -> docs.values.none { it.name == c } }
    }

    fun put(name: String, bytes: ByteArray, mime: String = "audio/ogg"): String {
        val uri = uriFor(name)
        docs[uri] = Doc(numbered(name), mime, bytes)
        return uri
    }

    /** What a listing of the folder shows. */
    fun listing(): List<String> = docs.values.map { it.name }.filter { !(hidesDotFiles && it.startsWith(".")) }

    fun named(name: String): Map.Entry<String, Doc>? = docs.entries.firstOrNull { it.value.name == name }

    override fun create(name: String, mime: String): String? {
        if (refuseHiddenCreate && name.startsWith(".")) return null
        return put(name, ByteArray(0), mime)
    }

    override fun write(uri: String): Boolean {
        if (failWrite) { docs[uri]?.bytes = content.copyOf(content.size / 2); return false }
        docs[uri]?.bytes = content.copyOf()
        return docs.containsKey(uri)
    }

    override fun rename(uri: String, name: String): String? {
        if (refuseRename) return null
        val doc = docs.remove(uri) ?: return null
        doc.name = numbered(name)
        doc.reportedMime = mimeAfterRename
        val newUri = if (pathIds) uriFor(doc.name) else uri
        docs[newUri] = doc
        if (renameThenThrow) throw IllegalStateException("provider threw after the rename")
        return newUri
    }

    override fun query(uri: String): StagedPublish.Doc? {
        if (queryThrows) throw IllegalStateException("provider not answering")
        return docs[uri]?.let { StagedPublish.Doc(it.name, it.reportedMime ?: it.mime, it.bytes.size.toLong()) }
    }

    override fun contentKey(uri: String, size: Long): String? =
        if (keyUnreadable) null else docs[uri]?.bytes?.let { keyOf(it) }

    override fun findByName(name: String): String? = named(name)?.key

    override fun delete(uri: String): Boolean {
        deleted += uri
        return docs.remove(uri) != null
    }

    companion object {
        fun keyOf(bytes: ByteArray): String = bytes.size.toString() + ":" + bytes.contentHashCode()
    }
}

/** An in-memory register for the tests. */
class FakeRegister : StagedPublish.Reg {
    val rows = LinkedHashMap<String, StagingRegister.Row>()
    var failAdd = false
    override fun add(row: StagingRegister.Row): Boolean { if (failAdd) return false; rows[row.uri] = row; return true }
    override fun remove(uri: String): Boolean { rows.remove(uri); return true }
    override fun find(uri: String): StagingRegister.Row? = rows[uri]
}
