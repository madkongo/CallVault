/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import com.baba.callvault.data.merge.*
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow

/** Historical records are inert. No audio, catalogue or metadata operation is replayed. */
internal object RunStop {
    enum class Told { STOPPED, BUSY, GONE, FAILED }
    data class Record(val legacy: Boolean, val fileName: String)
    internal var remove: (File) -> Boolean = { it.delete() }
    val pending = MutableStateFlow<List<Record>>(emptyList())

    private fun folder(c: Context, legacy: Boolean) =
        if (legacy) File(c.filesDir,"unmerge-journal") else RunJournal.folder(c.filesDir)

    private fun files(c: Context, legacy: Boolean): List<File> {
        val dir = folder(c,legacy)
        if (Files.notExists(dir.toPath())) return emptyList()
        return requireNotNull(MergeGuard.listFolder(dir)).filter {
            !it.name.endsWith(RunJournal.TEMP_SUFFIX) && (legacy || it.name.endsWith(RunJournal.SUFFIX) ||
                it.name.endsWith(RunJournal.BAD_SUFFIX))
        }
    }

    private fun warn(c: Context) {
        MergeGuard.unreadable.value = true
        CallEndLog.record(c,SafeLine.of(UnMergeLines.GUARD_UNREADABLE))
    }

    private fun close(c: Context, record: Record, file: File): Told {
        if (file.name in CallBusy.liveJournalFiles()) return Told.BUSY
        check(file.isFile && file.canonicalFile.parentFile == folder(c,record.legacy).canonicalFile)
        val text = MergeGuard.readFile(file)
        val key = if (record.legacy) {
            text.substringBeforeLast('\n',"").lineSequence().first { it.startsWith("#\t") }.substringAfter('\t').also { require(it.isNotBlank()) }
        } else (RunJournal.parse(text) as RunJournal.Read.Ok).journal.key
        if (RunJournal.Kind.entries.any { RunJournal.fileNameOf(it,key) in CallBusy.liveJournalFiles() }) return Told.BUSY
        if (!remove(file)) {
            pending.value = (pending.value + record).distinct()
            CallEndLog.record(c,SafeLine.of(UnMergeLines.RUN_JOURNAL_NOT_CLEARED))
            return Told.FAILED
        }
        pending.value = pending.value - record
        UnMergeStuckNotice.cancel(c,key,UnMergeStuckNotice.Why.ENDED)
        CallEndLog.record(c,SafeLine.of(UnMergeLines.HISTORY_CLOSED))
        return Told.STOPPED
    }

    suspend fun startup(c: Context): Boolean {
        var interrupted = false
        val locked = RecordingDeleter.withLockDeadline(RunClaim.CLAIM_LOCK_WAIT_MS) {
            for (legacy in listOf(false,true)) {
                val listed = try { files(c,legacy) } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { warn(c); continue }
                for (file in listed) try {
                    if (close(c,Record(legacy,file.name),file) == Told.STOPPED) interrupted = true
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { warn(c) }
            }
            true
        }
        if (locked == null) warn(c)
        return interrupted
    }

    suspend fun stop(c: Context, kind: RunJournal.Kind, key: String) =
        stop(c,Record(false,RunJournal.fileNameOf(kind,key)))

    suspend fun stop(c: Context, record: Record): Told {
        val result = try {
            RecordingDeleter.withLockDeadline(RunClaim.CLAIM_LOCK_WAIT_MS) {
                if (record.fileName in CallBusy.liveJournalFiles()) return@withLockDeadline Told.BUSY
                val file = files(c,record.legacy).firstOrNull { it.name == record.fileName }
                if (file == null) {
                    pending.value = pending.value - record
                    Told.GONE
                } else close(c,record,file)
            } ?: Told.FAILED
        } catch (e: CancellationException) { throw e }
          catch (_: Exception) { warn(c); Told.FAILED }
        if (result == Told.FAILED) CallEndLog.record(c,SafeLine.of(UnMergeLines.RUN_JOURNAL_NOT_CLEARED))
        return result
    }
}
