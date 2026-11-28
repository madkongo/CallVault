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
import androidx.core.net.toUri
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import java.util.concurrent.TimeUnit

/**
 * Retries the catalog writes the own-publish ledger holds (G16 §4.2, H1), one-off and unique. Each entry's document is looked up by its
 * URI (the local folder's provider, never Drive's); its row is written with the entry's own origin and that URI as the proof, so a row
 * the rescan catalogued as UNKNOWN meanwhile is upgraded ([RecordingOrigin.merge]). An entry leaves the ledger only when its write
 * succeeded, or when its document is proven gone (FileNotFound or no row; any other failure is unknown and keeps it).
 *
 * Q35: no network is involved; a write that fails again keeps the entry and the worker backs off (linear, 15 min); it is enqueued again
 * at app start while entries remain, and after every new ledger entry. It never gives up silently: each run writes one always-on line
 * with counts only.
 */
class OwnPublishDrainWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val r = OwnPublishDrain.drain(applicationContext)
        return if (r.kept > 0) Result.retry() else Result.success()
    }
}

object OwnPublishDrain {
    private const val TAG = "CV:OwnPublishDrain"
    const val WORK_NAME = "cv_own_publish_drain"
    private const val BACKOFF_MINUTES = 15L

    /** What one drain did; [kept] entries are retried later. */
    data class Report(val recorded: Int, val gone: Int, val kept: Int, val unreadable: Int)

    /** The document behind one ledger entry: its name, size and time, or why there is none. */
    internal sealed interface Doc {
        data class Found(val name: String, val size: Long, val lastModified: Long) : Doc
        data object Gone : Doc
        data object Unknown : Doc
    }

    /** Tests only: stands in for the document lookup. */
    @androidx.annotation.VisibleForTesting
    @Volatile internal var lookupForTest: ((Uri) -> Doc)? = null

    /** Enqueues the drain (KEEP: a queued or running drain reads the whole ledger anyway). */
    fun schedule(context: Context) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<OwnPublishDrainWorker>()
                .setBackoffCriteria(BackoffPolicy.LINEAR, BACKOFF_MINUTES, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }.onFailure { AppLogger.w(TAG, "Could not enqueue the own-publish drain: ${it.javaClass.simpleName}") }
    }

    /** At app start: enqueued again only while the ledger holds entries (Q35). One small file read. */
    fun scheduleIfPending(context: Context) {
        val read = OwnPublishLedger.read(context)
        if (read == null || read.entries.isNotEmpty() || read.unreadable > 0) schedule(context)
    }

    /** One pass over the ledger. Never throws except for cancellation. */
    suspend fun drain(context: Context): Report {
        val read = OwnPublishLedger.read(context) ?: run {
            UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_OWN_PUBLISH_LEDGER_UNREADABLE))
            return Report(0, 0, 1, 0)
        }
        val done = ArrayList<OwnPublishLedger.Entry>()
        var recorded = 0
        var gone = 0
        var kept = 0
        for (e in read.entries) {
            when (val doc = lookup(context, e.uri.toUri())) {
                Doc.Gone -> { done += e; gone++ }
                Doc.Unknown -> kept++
                is Doc.Found -> {
                    val failure = RecordingCatalog.recordLocalReporting(context, doc.name, e.uri.toUri(), doc.size, doc.lastModified, e.origin, fromDrain = true)
                    if (failure == null) { done += e; recorded++ } else kept++
                }
            }
        }
        if (!OwnPublishLedger.remove(context, done, dropUnreadable = true)) kept += done.size
        if (read.entries.isNotEmpty() || read.unreadable > 0) {
            UsbDebuggingEvents.record(context, SafeLine.of(LibraryLines.CATALOG_OWN_PUBLISH_DRAIN, Arg.count(recorded), Arg.count(gone), Arg.count(kept), Arg.count(read.unreadable)))
        }
        return Report(recorded, gone, kept, read.unreadable)
    }

    private fun lookup(context: Context, uri: Uri): Doc {
        lookupForTest?.let { return it(uri) }
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null, null, null,
            )?.use { c ->
                if (!c.moveToFirst()) return Doc.Gone
                val name = c.getString(0) ?: return Doc.Unknown
                Doc.Found(name, if (c.isNull(1)) 0L else c.getLong(1), if (c.isNull(2)) 0L else c.getLong(2))
            } ?: Doc.Unknown
        } catch (e: java.io.FileNotFoundException) {
            Doc.Gone
        } catch (e: Exception) {
            Doc.Unknown
        }
    }
}
