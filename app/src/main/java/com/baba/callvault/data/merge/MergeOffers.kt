/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.*
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** No persisted action. Only the head can be consumed, even across overlapping Home screens. */
internal object MergeOffers {
    private val queue = MutableStateFlow<List<MergeOffer>>(emptyList())
    val pending = queue.asStateFlow()

    fun deliver(outcome: MergeService.Outcome, selection: List<RecordingItem>? = null) {
        val result = when (outcome) {
            is MergeService.Outcome.Merged -> outcome.result
            is MergeService.Outcome.UnMerged -> outcome.result
            else -> null
        } ?: return
        val offer = if (selection == null) result else result.withSelection(selection)
        queue.update { it + offer }
    }

    fun close(offer: MergeOffer) { queue.update { it - offer } }

    fun take(offer: MergeOffer): Boolean {
        return queue.getAndUpdate { current ->
            if (current.firstOrNull() === offer) current.drop(1) else current
        }.firstOrNull() === offer
    }
}

internal enum class MergeIssue { OUTPUT, SELECTION, CALL_ACTIVE, BUSY }
internal class OutputProof(val id: Long, val row: RecordingEntry, val digest: ByteArray)

/** A catalog selection pins both copies. Legacy single-URI callers can still supply uncatalogued files. */
internal fun RecordingItem.matchesSelection(row: RecordingEntry?): Boolean {
    if (localUri == null && driveUri == null) return row == null ||
        uri.toString() == row.localUri || uri.toString() == row.driveUri
    return row != null && displayName == row.displayName && lastModified == row.lastModified &&
        localUri?.toString() == row.localUri && driveUri?.toString() == row.driveUri &&
        localSizeBytes == row.localSizeBytes && driveSizeBytes == row.driveSizeBytes &&
        uri == (localUri ?: driveUri)
}

internal class MergeOffer(
    val split: Boolean,
    private val sources: List<RecordingEntry>,
    val count: Int,
    private val outputs: List<OutputProof>,
    private val digests: List<ByteArray?>,
    val items: List<RecordingItem> = sources.mapNotNull(RecordingsRepository::toItem),
) {
    fun withSelection(selection: List<RecordingItem>) = MergeOffer(split,sources,count,outputs,digests,selection.toList())
    private val names = outputs.map { it.row.displayName }
    @Volatile private var displayed = false
    @Volatile private var expired: MergeIssue? = null

    suspend fun display(c: Context): MergeIssue? = withContext(Dispatchers.IO) {
        expired ?: validate(c,false).also { if (it != null) expired = it else displayed = true }
    }

    /** Claim and release in the same coroutine, including cancellation on the dispatcher's return trip. */
    suspend fun tap(c: Context, route: suspend () -> Unit): MergeIssue? = withContext(Dispatchers.IO) {
        expired?.let { return@withContext it }
        if (!displayed || !MergeOffers.take(this@MergeOffer)) return@withContext MergeIssue.BUSY
        var claim: CallBusy.Claim? = null
        try {
            val issue = try {
                MergeIO.checkCall(c)
                val reservation = RecordingDeleter.withLockDeadline(RunClaim.CLAIM_LOCK_WAIT_MS) {
                    if (names.isEmpty() || !outputsFree(c)) null
                    else CallBusy.claim(names,"offer:" + names.first())
                }
                claim = reservation
                if (reservation == null || !UploadLeases.awaitNone(c,names)) refuse(c,MergeIssue.OUTPUT)
                else {
                    CallBusy.activate(reservation)
                    CallEndLog.record(c, SafeLine.of(UnMergeLines.RUN_CLAIMED,Arg.code(if (split) RunJournal.Kind.UNMERGE else RunJournal.Kind.MERGE)))
                    validate(c,true)
                }
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { failure(c,e) }
            ensureActive()
            if (issue == null) route()
            issue
        } finally {
            claim?.let { CallBusy.release(it) }
        }
    }

    private suspend fun outputsFree(c: Context): Boolean {
        val trash = TrashedKeys.snapshotOrNull(c) ?: return false
        val pending = RecordingDatabase.get(c).pendingUserDeleteDao().names()
        return names.none { CallBusy.phaseOf(it) != null || trash.holdsName(it) || it in pending }
    }

    private fun refuse(c: Context, issue: MergeIssue): MergeIssue {
        CallEndLog.record(c,SafeLine.of(UnMergeLines.REFUSED,Arg.code(issue)))
        return issue
    }

    private fun failure(c: Context, e: Exception): MergeIssue {
        CallEndLog.record(c,SafeLine.of(UnMergeLines.THREW,Arg.count(5),Arg.cls(e)))
        return refuse(c,if (e is MergeIO.Refusal) MergeIssue.CALL_ACTIVE else MergeIssue.OUTPUT)
    }

    private suspend fun validate(c: Context, reserved: Boolean): MergeIssue? {
        try {
            MergeIO.checkCall(c)
            if (!selectionMatches(c)) return refuse(c,MergeIssue.SELECTION)
            if (count <= 0 || outputs.size != count || names.distinct().size != count ||
                !available(c,reserved) || !outputs.all { matchesOutput(c,it) }) return refuse(c,MergeIssue.OUTPUT)
            if (!items.indices.all { i ->
                    val item = items[i]
                    val digest = digests.getOrNull(i) ?: return@all false
                    readable(c,item.displayName,item.localUri,item.localSizeBytes,digest) &&
                        readable(c,item.displayName,item.driveUri,item.driveSizeBytes,digest)
                } || !selectionMatches(c)) return refuse(c,MergeIssue.SELECTION)
            if (!available(c,reserved)) return refuse(c,MergeIssue.OUTPUT)
            if (FreezeGate.holds(c,FrozenConsumer.MERGE)) return refuse(c,MergeIssue.BUSY)
            MergeIO.checkCall(c)
            return null
        } catch (e: CancellationException) { throw e }
          catch (e: Exception) { return failure(c,e) }
    }

    private suspend fun selectionMatches(c: Context): Boolean {
        val dao = RecordingDatabase.get(c).recordingDao()
        return items.isNotEmpty() && items.size == sources.size && items.indices.all { i ->
            val item = items[i]
            item.matchesSelection(sources[i]) && item.matchesSelection(dao.findByName(item.displayName))
        }
    }

    private suspend fun available(c: Context, reserved: Boolean): Boolean {
        val db = RecordingDatabase.get(c)
        val trash = TrashedKeys.snapshotOrNull(c) ?: return false
        val blocked = (trash.names + db.pendingUserDeleteDao().names()).map { it.substringBeforeLast('.').lowercase() }.toSet()
        val rows = db.recordingDao().getAll().associateBy { it.displayName }
        val keys = rows.values.flatMap { listOfNotNull(it.localUri,it.driveUri) }
            .groupingBy { RecordingDeleter.keyOf(Uri.parse(it)) }.eachCount()
        val used = hashSetOf<String>()
        for (proof in outputs) {
            val expected = proof.row
            val name = expected.displayName
            val row = rows[name] ?: return false
            if (db.recordingDao().rowIdFor(name) != proof.id || row.localUri != expected.localUri ||
                row.localSizeBytes != expected.localSizeBytes || row.lastModified != expected.lastModified) return false
        }
        for (row in outputs.map { it.row } + sources) {
            val name = row.displayName
            if (name.substringBeforeLast('.').lowercase() in blocked ||
                (!(reserved && name in names) && CallBusy.phaseOf(name) != null)) return false
            for (copy in listOfNotNull(row.localUri,row.driveUri)) {
                val uri = Uri.parse(copy)
                if (keys[RecordingDeleter.keyOf(uri)] != 1 || trash.holdsDocument(uri) || !used.add(RecordingDeleter.keyOf(uri))) return false
            }
        }
        val prefs = AppPreferences(c)
        val cutoff = RetentionPolicy.cutoffFor(prefs.getRetentionLocalDays(),System.currentTimeMillis())
        return prefs.getStorageCapBytes() <= 0L &&
            outputs.none { RetentionPolicy.isExpired(it.row.lastModified,cutoff) }
    }

    private fun matchesOutput(c: Context, proof: OutputProof): Boolean {
        val row = proof.row
        return readable(c,row.displayName,Uri.parse(requireNotNull(row.localUri)),row.localSizeBytes,proof.digest)
    }

    private fun readable(c: Context, name: String, uri: Uri?, size: Long?, expected: ByteArray): Boolean {
        if (uri == null) return true
        if (size == null || size <= 0) return false
        MergeIO.checkCall(c)
        val authority = uri.authority.orEmpty()
        val meta = DocumentProbe.bounded(c,authority,MergeIO.limitForTest ?: 4000L) { MergeIO.query(c,uri) }
        val doc = (meta as? DocumentProbe.Bounded.Value)?.value ?: return false
        if (doc.name != name || doc.size != size) return false
        MergeIO.checkCall(c)
        val result = DocumentProbe.bounded(c,authority,MergeIO.limitForTest ?: SafPublish.writeCapMs(size)) {
            requireNotNull(MergeIO.stream(c,uri)).use { input ->
                val hash = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                var remaining: Long = size
                while (remaining > 0L) {
                    MergeIO.checkCall(c)
                    val n = input.read(buf)
                    if (n <= 0 || n > remaining) return@use false
                    hash.update(buf,0,n)
                    remaining -= n
                }
                MergeIO.checkCall(c)
                input.read() == -1 && expected.contentEquals(hash.digest())
            }
        }
        return (result as? DocumentProbe.Bounded.Value)?.value == true
    }
}
