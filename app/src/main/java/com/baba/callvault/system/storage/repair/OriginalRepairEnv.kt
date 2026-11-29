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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.CallLogReader
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RepairPendingEntry
import com.baba.callvault.data.recordings.db.RepairSupersededEntry
import com.baba.callvault.data.transcripts.TranscriptRekey
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines
import java.io.File
import java.util.UUID

/** The phone's side of [OriginalRepairRunner]: G01's own paths for every step (design §5c, E3). */
internal open class OriginalRepairEnv(private val context: Context, private val isStopped: () -> Boolean) : OriginalRepairRunner.Env {
    private val media = AndroidRepairMedia()
    private val dao get() = RecordingDatabase.get(context).repairDao()

    open override fun callActive(): Boolean = CutOffRepairWorker.callUp(context)
    override fun stopped(): Boolean = isStopped()
    override fun elapsedMs(): Long = CaptureClock.elapsedMs()
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun newId(): String = UUID.randomUUID().toString()
    open override fun freeBytes(): Long = runCatching { context.filesDir.usableSpace }.getOrDefault(-1L)
    override fun workDir(): File = RepairOriginals.workDir(context).apply { mkdirs() }
    override fun record(line: SafeLine) = CallEndLog.record(context, line)
    open override fun notice(kind: CutOffRepairRunner.Notice) = CutOffRepairWorker.postNotice(context, kind)

    override suspend fun pending(): List<RepairPendingEntry> = dao.allPending()
    override suspend fun savePending(entry: RepairPendingEntry): Boolean = runCatchingSuspend { dao.upsertPending(entry) }.isSuccess
    override suspend fun dropPending(name: String): Boolean = runCatchingSuspend { dao.deletePending(name) }.isSuccess
    override suspend fun superseded(name: String): RepairSupersededEntry? = dao.findSuperseded(name)
    override suspend fun catalogRow(name: String): RecordingEntry? = RecordingDatabase.get(context).recordingDao().findByName(name)

    open override fun copyOriginal(uri: String, expectedSize: Long, dest: File, allowNonLocal: Boolean): OriginalRepairRunner.Copy =
        OriginalsIo.copyOriginal(context, uri, expectedSize, dest, allowNonLocal)

    open override fun documentModifiedMs(uri: String): Long? = OriginalsIo.documentModifiedMs(context, uri)

    open override suspend fun repair(raw: File, out: File, original: RepairPendingEntry, documentModifiedMs: Long?, shouldStop: () -> Boolean): RepairOutcome {
        val nameStart = RecordingsRepository.parseName(original.originalName).startedAtMillis
        val calls = nameStart?.let { runCatchingSuspend { CallLogReader.entriesSinceOrNull(context, OriginalReading.callLogSince(it)) }.getOrNull() }
        val match = OriginalReading.match(calls, nameStart)
        val clockLines = ClockChangeLog.read(File(context.filesDir, ClockChangeLog.DIR))
        val changed = ClockChangeLog.changedDuring(clockLines, null, null, nameStart, documentModifiedMs)
        record(
            SafeLine.of(
                RepairLines.RP_ORIG_READING, Arg.recording(original.originalName),
                RepairLog.word(
                    when (match) {
                        OriginalReading.CallMatch.Unreadable -> RepairLines.RP_CALL_LOG_UNREADABLE
                        OriginalReading.CallMatch.None -> RepairLines.RP_CALL_LOG_NONE
                        is OriginalReading.CallMatch.Unique -> RepairLines.RP_CALL_LOG_UNIQUE
                        OriginalReading.CallMatch.Ambiguous -> RepairLines.RP_CALL_LOG_AMBIGUOUS
                    },
                ),
                Arg.flag(nameStart != null), Arg.flag(documentModifiedMs != null), Arg.flag(changed),
            ),
        )
        val inputs = { journalBoot: Int?, journalStamp: Long? ->
            OriginalReading.inputs(
                match, nameStart, documentModifiedMs, changed, System.currentTimeMillis(), CaptureClock.elapsedMs(), CaptureClock.cachedBootCount(),
                journalBoot, journalStamp,
            )
        }
        val reference = ReferenceConfig.forRun(context)
        return CutOffRepair(media).repair(CutOffRepair.Input(raw, null, out, inputs, reference = reference::forChannels, shouldStop = shouldStop))
    }

    open override fun publish(raw: File, out: File, name: String, mime: String, repairId: String, budgetMs: Long, shouldStop: () -> Boolean): RepairPublish.Result =
        RepairFolder.publish(context, AppPreferences(context).getRecordingFolderUri(), raw, out, name, mime, repairId, budgetMs, shouldStop)

    override suspend fun recordCatalog(name: String, uri: String, size: Long, lastModified: Long): Boolean =
        RecordingCatalog.recordLocalReporting(context, name, Uri.parse(uri), size, lastModified, com.baba.callvault.data.recordings.db.RecordingOrigin.REPAIRED) == null

    override suspend fun dataRows(name: String): Int? = RepairOriginals.dataRows(context, name)
    override suspend fun rename(from: String, to: String): Boolean = TranscriptRekey.rename(context, from, to)
    override suspend fun resetFailedTranscript(name: String): Boolean = RepairOriginals.resetFailedTranscript(context, name)
    override suspend fun copySidecars(fromAudio: String, toAudio: String): Boolean = RecordingSidecars.copyFor(context, fromAudio, toAudio)
    override suspend fun markSuperseded(entry: RepairSupersededEntry): Boolean = runCatchingSuspend { dao.upsertSuperseded(entry) }.isSuccess
    override suspend fun writeSupersededBy(original: String, repaired: String): Boolean = RepairOriginals.markSidecar(context, original, repaired)

    open override suspend fun handOffs(name: String, uri: String, mime: String) {
        // G16 §2.1: the one after-save step. A repaired copy of a 2.5.1 original is a whole call the user asked to repair, not a
        // cut-off: FINISHED, not held, with no cut-off notice. Its length is stored by the step (the library shows its duration),
        // and its details file is NOT routed again: copySidecars already put it into every folder (no "name (1).json" in Drive).
        com.baba.callvault.system.storage.SavedCallSteps.afterSaved(context, repairedCopySaved(name, Uri.parse(uri), mime))
    }

    companion object {
        /** What the after-save step gets for a repaired 2.5.1 copy (Notes A and B of the G02-E2 rebase review). */
        internal fun repairedCopySaved(name: String, uri: Uri, mime: String) = com.baba.callvault.system.storage.SavedCallSteps.Saved(
            name, uri, mime, 0L, null, com.baba.callvault.system.storage.SavedCallSteps.Kind.FINISHED, held = false, cut = null,
            storeLength = true, sidecarAlreadyCopied = true,
        )
    }
}
