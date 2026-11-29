/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.WaitingPublisher
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines
import java.io.File
import com.baba.callvault.integrations.adb.BoundedName

/**
 * The folder side of a repair publish and of "Save raw file anyway" (G02-E §5d; decision 2026-11-27, review E1-1, E1-3):
 * [RepairPublish] over SAF where EVERY folder call has its own bound inside the caller's budget. A timeout, a busy slot or a
 * throw is UNKNOWN ([RepairPublish.Unknown]): the publish answers Retry, the raw is kept, and a half-created copy is deleted only by
 * the URI saved in the raw's note. The copy loop checks [shouldStop] (a call starting) between 64 KiB chunks.
 */
object RepairFolder {
    /** One folder metadata call (check, create, size, find, delete). */
    const val META_CAP_MS = 20_000L

    /**
     * The document's size, null only when the provider says it is gone, and a throw when it cannot say ([RepairPublish.Saf.size]'s
     * contract). DocumentFile.exists()/length() read any provider error as "gone" or 0, which would make a saved copy look deleted
     * and publish a second one (G-6, BabApps #431): MISSING/UNKNOWN come from [DocumentProbe], the size from the provider's own column.
     */
    private fun documentSize(context: Context, uri: Uri): Long? = when (DocumentProbe.stateOf(context, uri)) {
        DocState.MISSING -> null
        DocState.UNKNOWN -> throw java.io.IOException("the provider cannot say whether the copy exists")
        DocState.PRESENT -> context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
            ?: throw java.io.IOException("the provider gave no size for the copy")
    }

    /**
     * The document called [name] in [folder]: its URI, size and mtime; null only when the folder was listed and has no child of that
     * name. DocumentFile.findFile reads a failed listing as "no child", and length()/lastModified() read a provider error as 0, which
     * the crash-window resume would take for its own empty create (G02-E LOW): the listing must succeed, and the found document is
     * asked directly through [DocumentProbe]. Any other answer throws (UNKNOWN), so the publish answers Retry.
     */
    internal fun findDocument(context: Context, folder: Uri, name: String, listed: () -> com.baba.callvault.system.storage.DriveCopyProtocol.Listing = { listFolder(context, folder) }): RepairPublish.Found? {
        val listing = listed()
        val at = listing.names.indexOf(name).takeIf { it >= 0 } ?: return null
        val uri = listing.uris[at]
        return when (DocumentProbe.stateOf(context, uri)) {
            DocState.MISSING -> null
            DocState.UNKNOWN -> throw java.io.IOException("the provider cannot say whether the document exists")
            DocState.PRESENT -> context.contentResolver.query(
                uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null,
            )?.use { c ->
                if (!c.moveToFirst() || c.isNull(0) || c.isNull(1)) null else RepairPublish.Found(uri.toString(), c.getLong(0), c.getLong(1))
            } ?: throw java.io.IOException("the provider gave no size or time for the document")
        }
    }

    private fun listFolder(context: Context, folder: Uri) =
        SafHelper.listChildren(context, folder) ?: throw java.io.IOException("the folder could not be listed")

    /**
     * The crash-window lookups of ONE publish (Kotlin review LOW 3): the folder is listed once and the listing reused for every
     * candidate name; each found document is still asked directly ([findDocument]). A failed listing is never kept: the next lookup
     * lists again, and the failure throws (UNKNOWN).
     */
    internal class FolderLookup(private val context: Context, private val folder: Uri) {
        private val cached = java.util.concurrent.atomic.AtomicReference<com.baba.callvault.system.storage.DriveCopyProtocol.Listing?>(null)
        fun find(name: String): RepairPublish.Found? =
            findDocument(context, folder, name) { cached.get() ?: listFolder(context, folder).also { cached.set(it) } }
    }

    /** G02-E's debug fault, armed by a file (device runs); release builds fold this to false. */
    private fun midCopyCrash(context: Context): Boolean =
        com.baba.callvault.BuildConfig.DEBUG && RepairDebugFaults.take(File(context.filesDir, ClockChangeLog.DIR), RepairDebugFaults.Fault.REPAIR_CRASH_MID_COPY)

    /** Test seam (round 3, M2): the REAL RepairFolder, RepairPublish and StagedPublish over a fake provider. */
    @Volatile internal var providerForTest: com.baba.callvault.system.storage.StagedPublish.Saf? = null

    fun publish(
        context: Context, folder: Uri?, raw: File, src: File, name: String, mime: String, publishId: String, budgetMs: Long,
        shouldStop: () -> Boolean, keyPrefix: String = "",
    ): RepairPublish.Result {
        val target = folder ?: return RepairPublish.Result.Retry("no_folder")
        val deadline = CaptureClock.elapsedMs() + budgetMs
        val log = { line: SafeLine -> CallEndLog.record(context, SafeLine.of(RepairLines.RP_FOLDER_STEP, Arg.line(line))) }
        fun <T : Any> bounded(name: BoundedName, capMs: Long, work: () -> T?): T? {
            val what = name.key.removePrefix("cv-repair-")
            val cap = minOf(capMs, deadline - CaptureClock.elapsedMs())
            if (cap <= 0) throw RepairPublish.Unknown("$what: no time left in the attempt")
            return when (val r = BoundedCall.run(name, cap, log) { work() }) {
                is BoundedResult.Done -> r.value
                BoundedResult.NoValue -> null
                else -> throw RepairPublish.Unknown("$what: ${r.javaClass.simpleName}")
            }
        }
        val fake = providerForTest
        if (fake == null) {
            val problem = runCatching { bounded(BoundedName.REPAIR_FOLDER_CHECK, META_CAP_MS) { SafHelper.folderProblem(context, target) ?: "" } }.getOrNull()
            if (problem == null || problem.isNotEmpty()) return RepairPublish.Result.Retry("folder_not_usable_or_unknown")
        }
        val dir = if (fake != null) null else DocumentFile.fromTreeUri(context, target) ?: return RepairPublish.Result.Retry("folder_not_usable")
        val saf = object : RepairPublish.Saf {
            // G16 round 2: ONE publish path. The create IS the shared hidden-staging publish (publish id = the repair id, the private
            // copy's content key), each provider call its own bound, the copy stopping for a call, inside this attempt's deadline.
            // It returns the complete, renamed document, so write() only confirms its size.
            override fun create(name: String, mime: String): Pair<String, String>? =
                com.baba.callvault.system.storage.SafPublish.publish(
                    context, target, name, mime, src, com.baba.callvault.system.storage.StagingRegister.Caller.REPAIR, durable = true,
                    publishId = publishId, shouldStop = shouldStop, deadlineElapsedMs = deadline,
                    crashMidCopy = midCopyCrash(context),
                    // Round 3 (M2): the renamed final URI is committed into the raw's note at once, so a kill between the rename and
                    // RepairPublish's own commit leaves `publishingUri`, which its resume adopts or deletes by size + content key.
                    onRenamed = { t -> t.finalUri?.let { RepairState.update(raw, mapOf(keyPrefix + RepairPublish.KEY_PUBLISHING_URI to it)) } },
                )?.let { it.uri to it.name }
            override fun write(uri: String): Boolean = runCatching { size(uri) }.getOrNull() == src.length()
            override fun size(uri: String): Long? =
                if (fake != null) fake.query(uri)?.size else bounded(BoundedName.REPAIR_SIZE, META_CAP_MS) { documentSize(context, uri.toUri()) }
            private val lookup = FolderLookup(context, target)
            override fun find(name: String): RepairPublish.Found? =
                if (fake != null) fake.findByName(name)?.let { u -> fake.query(u)?.let { RepairPublish.Found(u, it.size, Long.MAX_VALUE) } }
                else bounded(BoundedName.REPAIR_FIND, META_CAP_MS) { lookup.find(name) }
            override fun delete(uri: String): Boolean =
                if (fake != null) fake.delete(uri)
                else bounded(BoundedName.REPAIR_DELETE, META_CAP_MS) { DocumentsContract.deleteDocument(context.contentResolver, uri.toUri()) } == true
            // G16 §2.4 (reconciled): a resume candidate is ours only with the content key of the bytes still kept privately; once
            // that file is gone, the stored URI + size. Bounded like every other folder call; a timeout is UNKNOWN (Retry).
            override fun contentMatches(uri: String): RepairPublish.Match {
                if (!src.isFile) return RepairPublish.Match.NO_PRIVATE_COPY
                val ours = com.baba.callvault.system.storage.SafPublish.privateKey(src) ?: return RepairPublish.Match.UNKNOWN
                val theirs = if (fake != null) fake.query(uri)?.let { fake.contentKey(uri, it.size) } ?: return RepairPublish.Match.UNKNOWN
                else runCatching {
                    bounded(BoundedName.REPAIR_KEY, META_CAP_MS) {
                        val size = documentSize(context, uri.toUri()) ?: return@bounded null
                        com.baba.callvault.data.recordings.FileFingerprint.of(context, uri.toUri(), size, 0L)?.contentKey()
                    }
                }.getOrNull() ?: return RepairPublish.Match.UNKNOWN
                return if (theirs == ours) RepairPublish.Match.SAME else RepairPublish.Match.DIFFERENT
            }
        }
        val notes = object : RepairPublish.Notes {
            override fun get(key: String): String? = RepairState.fields(raw)?.get(key)
            override fun commit(changes: Map<String, String?>): Boolean = RepairState.update(raw, changes)
        }
        return RepairPublish(saf, notes, keyPrefix).publish(publishId, name, mime, src.length(), System.currentTimeMillis(), WaitingPublisher::candidates)
    }
}
