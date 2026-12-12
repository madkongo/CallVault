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
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.data.transcripts.db.TrashEntry

/**
 * PART A (review M1, H2). One batch's folder listings: each folder is listed ONCE per batch (bounded, [TrashDocs.children]) and kept,
 * and the batch's own moves update the kept listing instead of listing again. A failed listing is kept too (null), so a slow
 * provider costs one bound per batch, not one per name.
 *
 * [locate] never uses a kept listing: it decides "gone", so it lists both places fresh.
 */
internal class TrashListings(private val context: Context) {

    private val kept = HashMap<Uri, TrashDocs.Children?>()

    /** [folder]'s children, from this batch's listing when there is one. Null = not listed (unknown). */
    fun children(folder: Uri): TrashDocs.Children? =
        if (kept.containsKey(folder)) kept[folder] else fresh(folder)

    /** [folder]'s children, listed now (and kept for the rest of the batch). */
    fun fresh(folder: Uri): TrashDocs.Children? = TrashDocs.children(context, folder).also { kept[folder] = it }

    /** The trash folder under [parent] from this batch's listing of [parent]; null when absent or not listed. */
    fun trashFolderOf(parent: Uri): Uri? = children(parent)?.byName?.get(TrashFolder.NAME)

    /** This batch moved [name] from [from] to [to], where it is now [newUri]. */
    fun moved(from: Uri, to: Uri, name: String, newUri: Uri) {
        kept[from]?.let { kept[from] = TrashDocs.Children(it.byName - name) }
        kept[to]?.let { kept[to] = TrashDocs.Children(it.byName + (name to newUri)) }
    }

    /** This batch made [name] in [parent]. */
    fun created(parent: Uri, name: String, uri: Uri) {
        kept[parent]?.let { kept[parent] = TrashDocs.Children(it.byName + (name to uri)) }
    }

    /** Where a phone copy is, by its name and size, looked for in BOTH the trash folder and its parent (review H2). */
    sealed interface Where {
        data class InTrash(val uri: Uri, val meta: TrashDocs.Meta.Present) : Where
        data class InParent(val uri: Uri, val meta: TrashDocs.Meta.Present) : Where
        /** Both places listed in full and neither holds the name: the file is gone. */
        data object Gone : Where
        /** A listing failed, a document did not answer, or a same-named file is not ours: unknown, which keeps. */
        data object Unknown : Where
    }

    /**
     * Looks for [e]'s phone copy by name in the trash folder and in its parent folder, both listed fresh. A file is ours when its
     * size matches the entry's (or the entry has none). The trash folder is looked at first: it is where a move that did not answer lands.
     */
    fun locate(e: TrashEntry): Where {
        val any = (e.trashLocalUri ?: e.origLocalUri)?.let(Uri::parse)
        val parent = e.localParentUri?.let(Uri::parse) ?: any?.let(TrashDocs::treeRoot) ?: return Where.Unknown
        val root = fresh(parent) ?: return Where.Unknown
        val folder = root.byName[TrashFolder.NAME]
        val inTrash = if (folder == null) emptyMap() else fresh(folder)?.byName ?: return Where.Unknown
        val trashed = ours(inTrash[e.displayName], e)
        if (trashed is Found.Ours) return Where.InTrash(trashed.uri, trashed.meta)
        val inParent = ours(root.byName[e.displayName], e)
        if (inParent is Found.Ours) return Where.InParent(inParent.uri, inParent.meta)
        return if (trashed == Found.Absent && inParent == Found.Absent) Where.Gone else Where.Unknown
    }

    private sealed interface Found {
        data class Ours(val uri: Uri, val meta: TrashDocs.Meta.Present) : Found
        data object Absent : Found
        data object Doubt : Found
    }

    private fun ours(uri: Uri?, e: TrashEntry): Found {
        if (uri == null) return Found.Absent
        val meta = TrashDocs.meta(context, uri) as? TrashDocs.Meta.Present ?: return Found.Doubt // listed a moment ago: never "gone"
        if (meta.isDir || (e.localSize != null && meta.size != e.localSize)) return Found.Doubt
        return Found.Ours(uri, meta)
    }

    companion object {
        /** The sidecar names that follow the audio [name]. */
        fun sidecarNames(name: String) = listOf(MetadataSidecar.sidecarNameFor(name), TranscriptSidecar.sidecarNameFor(name))
    }
}
