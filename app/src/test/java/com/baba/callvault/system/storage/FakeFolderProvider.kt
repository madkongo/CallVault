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
 * - a clash gets "name (1).ext", as providers number one;
 * - [calls] counts every provider call, and a name lookup on a non-path provider costs one call per child (DocumentFile.findFile).
 * - `timeoutOn` makes one operation answer [StagedPublish.Unknown], as a bound that ran out does.
 */
class FakeFolderProvider(
    var content: ByteArray,
    val hidesDotFiles: Boolean = true,
    override val pathIds: Boolean = true,
) : StagedPublish.Saf {
    data class Doc(var name: String, val mime: String, var bytes: ByteArray, var reportedMime: String? = null)

    val docs = LinkedHashMap<String, Doc>()
    val deleted = ArrayList<String>()
    private var next = 0
    var calls = 0
    val log = ArrayList<String>()

    var refuseHiddenCreate = false
    var refuseRename = false
    var renameThenThrow = false
    var failWrite = false
    var queryThrows = false
    var keyUnreadable = false
    var mimeAfterRename: String? = null
    var timeoutOn: Set<String> = emptySet()
    var stopWrite = false
    val runningWrites = HashSet<String>()

    private fun bound(op: String) {
        calls++; log += op
        if (op in timeoutOn) throw StagedPublish.Unknown("$op timed out")
    }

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
        bound("create")
        if (refuseHiddenCreate && name.startsWith(".")) return null
        return put(name, ByteArray(0), mime)
    }

    override fun write(uri: String): StagedPublish.Write {
        bound("write")
        if (killMidWrite) { killMidWrite = false; docs[uri]?.bytes = content.copyOf(content.size / 2); throw KillSignal() }
        if (stopWrite) { docs[uri]?.bytes = content.copyOf(content.size / 3); return StagedPublish.Write.STOPPED }
        if (failWrite) { docs[uri]?.bytes = content.copyOf(content.size / 2); return StagedPublish.Write.FAILED }
        docs[uri]?.bytes = content.copyOf()
        return if (docs.containsKey(uri)) StagedPublish.Write.OK else StagedPublish.Write.FAILED
    }

    override fun writeRunning(publishId: String): Boolean = publishId in runningWrites

    val runningCreates = HashSet<String>()
    override fun createRunning(publishId: String): Boolean = publishId in runningCreates

    /** A kill inside the next write: half the bytes land, then the process "dies" (an Error nothing in the publish catches). */
    var killMidWrite = false

    override fun rename(uri: String, name: String): String? {
        bound("rename")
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
        bound("query")
        if (queryThrows) throw IllegalStateException("provider not answering")
        return docs[uri]?.let { StagedPublish.Doc(it.name, it.reportedMime ?: it.mime, it.bytes.size.toLong()) }
    }

    override fun contentKey(uri: String, size: Long): String? {
        bound("key")
        return if (keyUnreadable) null else docs[uri]?.bytes?.let { keyOf(it) }
    }

    override fun findByName(name: String): String? {
        if (pathIds) bound("lookup") else repeat(maxOf(1, docs.size)) { bound("lookup") } // findFile: one query per child
        return named(name)?.key
    }

    override fun delete(uri: String): Boolean {
        bound("delete")
        deleted += uri
        return docs.remove(uri) != null
    }

    /** Stands in for a process kill in the fake. */
    class KillSignal : Error("killed")

    companion object {
        /** The same content key the real code reads (G01 FileFingerprint), so a private file and a document compare as in production. */
        fun keyOf(bytes: ByteArray): String =
            com.baba.callvault.data.recordings.FileFingerprint.compute(bytes.size.toLong(), 0L) { offset, length ->
                bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
            }.contentKey()
    }
}

/** An in-memory register for the tests. */
class FakeRegister : StagedPublish.Reg {
    val rows = LinkedHashMap<String, StagingRegister.Row>()
    var failPut = false
    var unreadable = false
    val events = ArrayList<String>()
    override fun put(row: StagingRegister.Row): Boolean { events += "put"; if (failPut) return false; rows[row.publishId] = row; return true }
    override fun stage(publishId: String, uri: String): Boolean {
        events += "stage"
        rows[publishId] = rows[publishId]?.copy(state = StagingRegister.State.STAGED, uri = uri) ?: return false
        return true
    }
    override fun remove(publishId: String): Boolean { events += "remove"; rows.remove(publishId); return true }
    override fun removeUri(uri: String): Boolean { rows.values.removeAll { it.uri == uri }; return true }
    override fun supersede(publishId: String): Boolean {
        rows[publishId] = rows[publishId]?.copy(state = StagingRegister.State.SUPERSEDED) ?: return false
        return true
    }
    override fun direct(publishId: String, uri: String): Boolean {
        rows[publishId] = rows[publishId]?.copy(state = StagingRegister.State.DIRECT, uri = uri) ?: return false
        return true
    }
    override fun all(): List<StagingRegister.Row>? = if (unreadable) null else rows.values.toList()
}
