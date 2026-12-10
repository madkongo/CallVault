/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import android.content.Context
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.data.health.CallLogReader
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.callwatch.CallWatchSessions
import com.baba.callvault.server.callwatch.CallWatchWire
import com.baba.callvault.services.boot.BootUnlockJudge
import com.baba.callvault.services.boot.CallVerdict
import com.baba.callvault.services.recording.callwatch.CallWatchAdoptPolicy.Judged
import com.baba.callvault.services.recording.callwatch.CallWatchAdoptPolicy.Result
import com.baba.callvault.services.recording.callwatch.CallWatchAdoptPolicy.Why
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.system.storage.WaitingRecordingsWorker
import com.baba.callvault.utils.RecordingFileNameFormatter
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallWatchLines
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.Date

/**
 * Adoption of the recorder's ENDED watch recordings (design 2026-12-10 §5.7): find → adopt → judge → publish | delete | hold, one
 * serialised run, idempotent per session id. A live session (RECORDING or ENDING) is left for the next run. Kept recordings go into
 * waiting storage, which saves them into the recording folder and the library (the proven path of a call whose folder failed); deleted
 * ones never leave the app; held ones wait in `files/callwatch/held/` until they can be judged. Blocking: call off the main thread.
 */
object CallWatchAdoption {
    private const val MATCH_MS = 60_000L
    private const val CALL_LOG_TIMEOUT_MS = 3_000L
    private const val MAX_ROWS = 20

    @Synchronized
    fun run(context: Context, svc: IRecorderService, gate: CallWatchGate = CallWatchGate.forService(context, svc)) {
        val ended = try {
            gate.ask(svc) { CallWatchSessions.parse(it.callWatchSession()) }.orEmpty().filter { it.state == CallWatchSessions.State.ENDED }
        } catch (e: Exception) { return log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(e))) }
        ended.forEach { s -> runCatching { adoptOne(context, svc, gate, s.id) }.onFailure { log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(it))) } }
    }

    private fun adoptOne(context: Context, svc: IRecorderService, gate: CallWatchGate, id: String) {
        val bundle: Bundle = gate.ask(svc) { it.adoptSession(id) } ?: return
        // The recorder hands dups of the spare's fds; the files are the app's own (same inodes), so the dups are only closed here.
        listOf(CallWatchWire.KEY_AUDIO, CallWatchWire.KEY_JOURNAL, CallWatchWire.KEY_FACTS_FD).forEach { k ->
            @Suppress("DEPRECATION") (bundle.getParcelable(k) as? ParcelFileDescriptor)?.let { runCatching { it.close() } }
        }
        if (bundle.containsKey(CallWatchWire.KEY_REFUSED)) return
        val facts = CallWatchAdoptPolicy.parseFacts(bundle.getString(CallWatchWire.KEY_FACTS)) ?: return
        val incoming = facts["dir"]?.let { it == "in" }
        val start = facts["start_wall"]?.toLongOrNull() ?: 0L
        val row = findRow(context, start, incoming)
        val decision = CallWatchAdoptPolicy.decide(facts, judge(context, row), nowSettings(context))
        val dir = if (incoming == false) RecordingDirection.OUTGOING else RecordingDirection.INCOMING
        when (decision.result) {
            Result.DELETE -> deleteRecording(context, id)
            Result.HOLD -> hold(context, id)
            Result.PUBLISH -> publish(context, id, facts, start, dir, (row as? RowRead.Found)?.entry?.number)
        }
        log(context, SafeLine.of(CallWatchLines.CW_ADOPT, Arg.code(decision.result), Arg.code(decision.why), Arg.code(dir)))
    }

    /** Review C1: the user's settings now (master, phone calls, number rules), never only the recorder's armed policy. */
    private fun nowSettings(context: Context): CallWatchAdoptPolicy.Now {
        val p = CallWatchArming.policyFrom(AppPreferences(context))
        return CallWatchAdoptPolicy.Now(p.recordingOn, p.numberRuleIncoming, p.numberRuleOutgoing)
    }

    private sealed interface RowRead {
        data class Found(val entry: CallLogEntry) : RowRead
        data class Missing(val why: Why) : RowRead
    }

    private fun findRow(context: Context, start: Long, incoming: Boolean?): RowRead =
        when (val r = CallLogReader.entriesBetween(context, start - MATCH_MS, start + MATCH_MS, MAX_ROWS, CALL_LOG_TIMEOUT_MS)) {
            is CallLogReader.WindowRead.Unknown ->
                RowRead.Missing(if (r.why == CallLogReader.WindowUnknown.NO_PERMISSION) Why.NO_PERMISSION else Why.JUDGE_FAILED)
            is CallLogReader.WindowRead.Rows -> r.entries.filter { incoming == null || it.isIncoming == incoming }
                .minByOrNull { kotlin.math.abs(it.startedAt - start) }?.let { RowRead.Found(it) } ?: RowRead.Missing(Why.NO_ROW)
        }

    private fun judge(context: Context, row: RowRead): Judged = when (row) {
        is RowRead.Missing -> Judged.Cannot(row.why)
        is RowRead.Found -> when (runBlocking { BootUnlockJudge(context, AppPreferences(context)).judge(row.entry) }) {
            is CallVerdict.Counted -> Judged.Kept
            is CallVerdict.SkippedByRule -> Judged.Excluded
            is CallVerdict.Unknown -> Judged.Cannot(Why.JUDGE_FAILED)
        }
    }

    private fun publish(context: Context, id: String, facts: Map<String, String>, start: Long, dir: RecordingDirection, number: String?) {
        val codec = AudioSettingResolver.codec(facts["codec"]).value
        val name = RecordingFileNameFormatter.formatFileName(context, RecordingMetadata(rawPhoneNumber = number, direction = dir), codec, startedAt = Date(start))
        val audio = File(CallWatchSpares.dir(context), "$id.audio")
        WaitingRecordings.adopt(context, audio, name, codec.mimeType, WaitingRecordings.Kind.PHONE_CALL, finished = true, live = false, durable = true)
            ?: throw IllegalStateException("waiting storage refused")
        removeLeftovers(context, id)
        WaitingRecordingsWorker.schedule(context)
    }

    /** An excluded or skipped call is deleted, never published; while a distribution freeze holds, it is held instead (G09-A). */
    private fun deleteRecording(context: Context, id: String) {
        if (com.baba.callvault.data.settings.DistributionFreeze.active(AppPreferences(context))) return hold(context, id)
        parts(context, id).forEach { it.delete() }
    }

    /** The spare's journal and facts after its audio moved into waiting storage: our own files, no recording. */
    private fun removeLeftovers(context: Context, id: String) = parts(context, id).forEach { it.delete() }

    private fun hold(context: Context, id: String) {
        val held = File(context.filesDir, "callwatch/held").apply { mkdirs() }
        parts(context, id).forEach { f -> if (java.nio.file.Files.exists(f.toPath()) && !f.renameTo(File(held, f.name))) throw IllegalStateException("hold move failed") }
    }

    private fun parts(context: Context, id: String) = listOf("audio", "journal", "facts").map { File(CallWatchSpares.dir(context), "$id.$it") }

    private fun log(context: Context, line: SafeLine) { runCatching { CallEndLog.record(context, line) } }
}
