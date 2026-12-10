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
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DocAnswer
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/** One device copy, judged with two proofs (BabApps #557). Only GONE lets a caller remove the user's data. */
enum class DeviceCopyState { PRESENT, GONE, FOLDER_UNREADABLE, UNKNOWN }

/** What the copy's own folder listing said, for the always-on line. */
enum class CopyFolderRead { NAME_LISTED, NAME_ABSENT, UNREADABLE, PARTIAL, FOLDER_GONE, NO_TREE }

/**
 * Judges device copies the way the folder rescan does (BabApps #557): a copy is GONE only when BOTH
 *
 * 1. its OWN folder (the tree it was granted under, not today's recordings folder) is listed in full and the name is absent, and
 * 2. the document itself says it is missing: no row, FileNotFoundException, or the provider's missing-file IllegalArgumentException
 *    ([DeviceFolderRescan.isMissingFileReport], which never counts "No root for …", the words for an SD card that is not mounted).
 *
 * A folder that cannot be listed (a lost grant, a removed card, a provider error, a timeout) is FOLDER_UNREADABLE, whatever the document
 * said, with one exception (round 2): the FOLDER itself was deleted. That is proven when we still HOLD its persisted grant and the
 * provider's missing-file report names the folder's own tree document (the copy's report "Missing file for <tree id> at …", or the tree
 * document's own answer). Then every copy under it is GONE, as 2.5.1 did. A grant we no longer hold, a SecurityException and "No root
 * for …" (an SD card that is not mounted) never prove it. A listing that still holds the name, or a document that answers neither yes nor no, is UNKNOWN. A copy that is not a tree
 * document has no folder to list and stays UNKNOWN when it does not answer PRESENT.
 *
 * One instance per delete run: each folder is listed at most once (bounded, through [DocumentProbe.bounded]), and every UNKNOWN or
 * FOLDER_UNREADABLE is counted by its reason and written to the always-on log once per reason by [flush], never once per copy.
 */
class DeviceCopyCheck(private val context: Context) {

    /** Listings already read in this run, by folder (authority, tree id, listed document id); null value = could not be listed. */
    private val listings = HashMap<String, Set<String>?>()

    /** Folders whose listing came back partial (still loading, or an error flagged): UNKNOWN, never unreadable (a cloud folder). */
    private val partialFolders = HashSet<String>()

    /** Whether each tree's folder is proven deleted, by tree; read once per run. */
    private val goneFolders = HashMap<String, Boolean>()

    /** Kept copies by the reason they were kept, and copies judged GONE by how, for [flush]. */
    private val kept = LinkedHashMap<KeptKey, Int>()
    private val gone = LinkedHashMap<CopyFolderRead, Int>()

    /** Folders whose listing failed in this run, by the class of what was thrown (null: no cursor or a partial answer), for [flush]. */
    private val listingFailures = LinkedHashMap<kotlin.reflect.KClass<out Throwable>?, Int>()

    private data class KeptKey(
        val state: DeviceCopyState, val why: com.baba.callvault.system.storage.DocUnknownWhy, val failure: kotlin.reflect.KClass<out Throwable>?,
        val missingFileReport: Boolean, val folder: CopyFolderRead,
    )

    /**
     * A listing the caller already holds for [folder] (the deleter lists the recordings folder anyway): no second query for it. Only a
     * listing of the TREE ROOT is taken: a folder URI that points at a subfolder of its tree is skipped, never filed under the root.
     */
    fun seed(folder: Uri, names: Collection<String>) {
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(folder) }.getOrNull() ?: return
        val docId = runCatching { DocumentsContract.getDocumentId(folder) }.getOrNull() ?: treeId
        if (docId != treeId) return
        folderKey(folder.authority, treeId, treeId).let { listings.putIfAbsent(it, names.toSet()) }
    }

    /** The state of the device copy at [uri] named [name] (the catalog's name; null when unknown), given the probe's [answer]. */
    fun judge(uri: Uri, name: String?, answer: DocAnswer): DeviceCopyState {
        if (answer.state == DocState.PRESENT) return DeviceCopyState.PRESENT
        val tree = DeviceFolderRescan.treeOf(uri)
        val names = setOfNotNull(name, nameFromDocumentId(uri)).filter { it.isNotEmpty() }
        // The missing-file report is Android's own storage provider's words; any other provider's IllegalArgumentException proves nothing.
        val report = answer.missingFileReport && uri.authority == EXTERNAL_STORAGE
        val folder = when {
            tree == null || names.isEmpty() -> CopyFolderRead.NO_TREE
            else -> {
                val parentId = parentIdOf(uri, tree)
                when (val listed = listingOf(tree, parentId)) {
                    null -> when {
                        folderKeyOf(tree, parentId) in partialFolders -> CopyFolderRead.PARTIAL
                        report && isFolderGone(tree, answer) -> CopyFolderRead.FOLDER_GONE
                        else -> CopyFolderRead.UNREADABLE
                    }
                    else -> if (names.any { it in listed }) CopyFolderRead.NAME_LISTED else CopyFolderRead.NAME_ABSENT
                }
            }
        }
        val fileSaysMissing = answer.state == DocState.MISSING || report
        val state = when {
            folder == CopyFolderRead.UNREADABLE -> DeviceCopyState.FOLDER_UNREADABLE
            folder == CopyFolderRead.FOLDER_GONE && fileSaysMissing -> DeviceCopyState.GONE
            folder == CopyFolderRead.NAME_ABSENT && fileSaysMissing -> DeviceCopyState.GONE
            else -> DeviceCopyState.UNKNOWN
        }
        if (state == DeviceCopyState.GONE) {
            gone[folder] = (gone[folder] ?: 0) + 1
        } else {
            val key = KeptKey(state, answer.why, answer.failure, answer.missingFileReport, folder)
            kept[key] = (kept[key] ?: 0) + 1
        }
        return state
    }

    /** Writes the run's always-on lines: one per reason a copy was kept, per way a copy was judged GONE, per failed listing. Never throws. */
    fun flush() {
        kept.forEach { (k, count) ->
            val line = if (k.failure != null) {
                SafeLine.of(
                    LibraryLines.DELETE_DEVICE_COPY_KEPT_THREW, Arg.code(k.state), Arg.cls(k.failure), Arg.flag(k.missingFileReport),
                    Arg.code(k.folder), Arg.count(count),
                )
            } else {
                SafeLine.of(
                    LibraryLines.DELETE_DEVICE_COPY_KEPT, Arg.code(k.state), Arg.code(k.why), Arg.flag(k.missingFileReport),
                    Arg.code(k.folder), Arg.count(count),
                )
            }
            runCatching { CallEndLog.record(context, line) }
        }
        // A copy absent from its folder whose document says missing may have been renamed or moved outside the app: say so, no name.
        gone.forEach { (folder, count) -> runCatching { CallEndLog.record(context, SafeLine.of(LibraryLines.DELETE_DEVICE_COPY_GONE, Arg.code(folder), Arg.count(count))) } }
        listingFailures.forEach { (cls, count) ->
            val line = if (cls != null) SafeLine.of(LibraryLines.DEVICE_COPY_LISTING_FAILED_THREW, Arg.cls(cls), Arg.count(count))
            else SafeLine.of(LibraryLines.DEVICE_COPY_LISTING_FAILED, Arg.count(count))
            runCatching { CallEndLog.record(context, line) }
        }
        kept.clear()
        gone.clear()
        listingFailures.clear()
    }

    /** The names at the root of [tree], listed once per run under the probe's bound; null when it could not be listed in full. */
    fun listingOf(tree: Uri): Set<String>? =
        runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()?.let { listingOf(tree, it) }

    /** The names in the folder [parentId] of [tree], listed once per run under the probe's bound; null when not listed in full. */
    private fun listingOf(tree: Uri, parentId: String): Set<String>? {
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return null
        val key = folderKey(tree.authority, treeId, parentId)
        if (key in listings) return listings[key]
        val listed = when (val r = DocumentProbe.bounded(context, tree.authority.orEmpty()) { signal -> readListing(tree, parentId, signal) }) {
            is DocumentProbe.Bounded.Value -> when (val l = r.value) {
                is DeviceFolderRescan.FolderListing.Names -> l.names
                DeviceFolderRescan.FolderListing.Partial -> { partialFolders += key; null }
                DeviceFolderRescan.FolderListing.NoCursor -> { noteListingFailure(null); null }
            }
            is DocumentProbe.Bounded.Failed -> { noteListingFailure(r.failure?.let { it::class }); null }
        }
        listings[key] = listed
        return listed
    }

    private fun noteListingFailure(cls: kotlin.reflect.KClass<out Throwable>?) {
        listingFailures[cls] = (listingFailures[cls] ?: 0) + 1
    }

    /**
     * Whether [tree]'s folder itself was deleted (round 2): we still hold its persisted read grant (so a SecurityException cannot be the
     * cause), and a missing-file report (never "No root for", see [DeviceFolderRescan.isMissingFileReport]) names the tree's own document,
     * either in the copy's [answer] or in the tree document's own answer. A plain "not found" is never enough (round 3: a raw
     * FileNotFoundException can be a volume that is not mounted). Never throws; any doubt is false, and a throw is logged by class.
     */
    private fun isFolderGone(tree: Uri, answer: DocAnswer): Boolean = runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        // Internal storage only: a volume being mounted or removed (SD card, USB OTG) also reports "Missing file" for its folders.
        if (tree.authority != EXTERNAL_STORAGE || !treeId.startsWith(INTERNAL_VOLUME)) return@runCatching false
        if (answer.missingFileReport && answer.missingDocumentId == treeId) return@runCatching holdsGrant(tree)
        goneFolders.getOrPut(folderKey(tree.authority, treeId, treeId)) {
            holdsGrant(tree) && DocumentProbe.probe(context, DocumentsContract.buildDocumentUriUsingTree(tree, treeId)).let { own ->
                own.missingFileReport && own.missingDocumentId == treeId
            }
        }
    }.getOrElse {
        runCatching { CallEndLog.record(context, SafeLine.of(LibraryLines.DEVICE_COPY_FOLDER_GONE_CHECK_FAILED, Arg.cls(it))) }
        false
    }

    /** Whether the app still holds a persisted read grant on [tree] (one binder read, no provider I/O). */
    private fun holdsGrant(tree: Uri): Boolean {
        val key = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return false
        return context.contentResolver.persistedUriPermissions.any {
            it.isReadPermission && it.uri.authority == tree.authority && runCatching { DocumentsContract.getTreeDocumentId(it.uri) }.getOrNull() == key
        }
    }

    /** A listing that throws (a SecurityException for a lost grant, the provider's error for a missing volume) comes back as Failed. */
    private fun readListing(tree: Uri, parentId: String, signal: android.os.CancellationSignal): DeviceFolderRescan.FolderListing =
        DeviceFolderRescan.listFolderOrThrow(context, tree, signal, parentId)

    private companion object {
        const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"
        const val INTERNAL_VOLUME = "primary:"

        fun folderKeyOf(tree: Uri, parentId: String): String? =
            runCatching { folderKey(tree.authority, DocumentsContract.getTreeDocumentId(tree), parentId) }.getOrNull()

        fun folderKey(authority: String?, treeId: String, parentId: String) = "$authority|$treeId|$parentId"

        /**
         * The folder that holds the document at [uri]: its parent in a path-like id under the tree ("primary:Recordings/sub/x.ogg" in tree
         * "primary:Recordings" gives "primary:Recordings/sub"), otherwise the tree root.
         */
        fun parentIdOf(uri: Uri, tree: Uri): String {
            val treeId = DocumentsContract.getTreeDocumentId(tree)
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return treeId
            if (!docId.contains('/')) return treeId
            val parent = docId.substringBeforeLast('/')
            // A tree on a whole volume ("primary:") has children "primary:Recordings/…", without a slash after the tree id.
            val under = parent == treeId || parent.startsWith("$treeId/") || (treeId.endsWith(":") && parent.startsWith(treeId))
            return if (under) parent else treeId
        }

        /** The file name in a path-like document id ("primary:Recordings/x.ogg" gives "x.ogg"); null when the id is not path-like. */
        fun nameFromDocumentId(uri: Uri): String? = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            ?.takeIf { it.contains('/') }?.substringAfterLast('/')
    }
}
