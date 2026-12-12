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
 * Adoption of the call watch's recordings (design 2026-12-10 §5.7): judge, then publish | delete | hold, one serialised run, idempotent
 * per recording. Kept recordings go into waiting storage, which saves them into the recording folder and the library (the proven path of a
 * call whose folder failed); deleted ones never leave the app; held ones wait in `files/callwatch/held/` until they can be judged.
 * Blocking: call off the main thread.
 *
 * No watch recording is ever lost (review H6 + sf HIGHs). One pass, in this order:
 * 1. every ENDED spare the recorder holds is adopted, acted on, and only THEN confirmed (`discardWatchSession`), so a death or a failure
 *    in between leaves it with the recorder for the next pass; one already acted on (its audio gone from the spare folder) is only confirmed;
 * 2. every spare on disk with audio that the recorder does not hold (a reboot, an update, a recorder death) is rescued through the same
 *    judge, unless it was written in the last [RESCUE_QUIET_MS] (another host's live capture); an unreachable recorder touches nothing;
 * 3. every held call is judged again; the ones still held are counted in the always-on log and in the waiting-calls notice.
 */
object CallWatchAdoption {
    private const val MATCH_MS = 60_000L
    private const val CALL_LOG_TIMEOUT_MS = 3_000L
    private const val MAX_ROWS = 20

    /** A spare whose audio changed this recently may be a live capture of a host the app is not talking to: never rescued. */
    const val RESCUE_QUIET_MS = 120_000L

    /** Where an acted-on recording came from, for the log. */
    enum class From { RECORDER, DISK, HELD }

    /** The recorder's answer to a confirm or an adopt, as a closed word. */
    enum class Answer { RELEASED, REFUSED_LIVE, REFUSED_UNKNOWN, REFUSED_DUP, REFUSED_OTHER, NO_CALL, UNEXPECTED }

    /** Slack after [RESCUE_QUIET_MS] before the one later pass (fix round 2 N2), so the skipped spare is past the quiet rule then. */
    private const val RESCUE_SLACK_MS = 5_000L

    /** Runs [job] once after [ms], off the caller's thread. A test seam; production uses one short-lived daemon thread. */
    @Volatile internal var later: (ms: Long, job: () -> Unit) -> Unit = { ms, job ->
        Thread({ if (runCatching { Thread.sleep(ms) }.isSuccess) job() }, "cv-callwatch-rescue").apply { isDaemon = true; start() }
    }

    /** The trim's media work (ClipCutter + MediaMetadataRetriever); a test seam. */
    @Volatile internal var trimMedia: (Context) -> CallWatchTrim.Media = { AndroidTrimMedia(it) }

    private val rescueQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    @Synchronized
    fun run(context: Context, svc: IRecorderService, gate: CallWatchGate = CallWatchGate.forService(context, svc)) = runPass(context, svc, gate, retry = false)

    private fun runPass(context: Context, svc: IRecorderService, gate: CallWatchGate, retry: Boolean) {
        // The recorder's own list is the source of truth for what it holds; unreadable (dead, older, refused) → nothing is touched.
        val holds = try { gate.ask(svc) { CallWatchSpareList.parse(it.listSpares()) } } catch (e: Exception) {
            return log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(e)))
        } ?: return
        holds.filterValues { it == "ENDED" }.keys.forEach { id ->
            runCatching { adoptOne(context, svc, gate, id) }.onFailure { log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(it))) }
        }
        val quietSkipped = runCatching { rescueDisk(context, holds.keys) }
            .onFailure { log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(it))) }.getOrDefault(false)
        if (quietSkipped && !retry) rescueLater(context, svc, gate)
        runCatching { rejudgeHeld(context) }.onFailure { log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(it))) }
    }

    /** Held calls waiting for a judgement, for the waiting-calls notice. */
    fun heldCount(context: Context): Int = runCatching { CallWatchDisk.heldCount(heldDir(context)) }.getOrDefault(0)

    fun heldDir(context: Context) = File(context.filesDir, "callwatch/held")

    private fun adoptOne(context: Context, svc: IRecorderService, gate: CallWatchGate, id: String) {
        val bundle: Bundle = gate.ask(svc) { it.adoptSession(id) } ?: return
        // The recorder hands dups of the spare's fds; the files are the app's own (same inodes), so the dups are only closed here.
        listOf(CallWatchWire.KEY_AUDIO, CallWatchWire.KEY_JOURNAL, CallWatchWire.KEY_FACTS_FD).forEach { k ->
            @Suppress("DEPRECATION") (bundle.getParcelable(k) as? ParcelFileDescriptor)?.let { runCatching { it.close() } }
        }
        bundle.getString(CallWatchWire.KEY_REFUSED)?.let { why ->
            return log(context, SafeLine.of(CallWatchLines.CW_ADOPT_REFUSED, Arg.code(refusal(why))))
        }
        val facts = CallWatchAdoptPolicy.parseFacts(bundle.getString(CallWatchWire.KEY_FACTS))
            ?: return log(context, SafeLine.of(CallWatchLines.CW_ADOPT_UNREADABLE, Arg.code(From.RECORDER)))
        val dir = CallWatchSpares.dir(context)
        if (!File(dir, "$id.audio").exists()) {
            // An earlier pass already published, held or deleted it and died before its confirm: confirm now, never act twice.
            removeLeftovers(context, dir, id, From.RECORDER)
            log(context, SafeLine.of(CallWatchLines.CW_ADOPT_GONE, Arg.code(confirm(svc, gate, id))))
            return
        }
        act(context, dir, id, facts, From.RECORDER)
        val answer = confirm(svc, gate, id)
        if (answer != Answer.RELEASED) log(context, SafeLine.of(CallWatchLines.CW_ADOPT_UNCONFIRMED, Arg.code(answer)))
    }

    private fun confirm(svc: IRecorderService, gate: CallWatchGate, id: String): Answer = runCatching {
        when (gate.ask(svc) { it.discardWatchSession(id) }) { null -> Answer.NO_CALL; CallWatchWire.RELEASED -> Answer.RELEASED; else -> Answer.UNEXPECTED }
    }.getOrDefault(Answer.NO_CALL)

    private fun refusal(why: String) = when (why) {
        "live" -> Answer.REFUSED_LIVE; "unknown" -> Answer.REFUSED_UNKNOWN; "dup_failed" -> Answer.REFUSED_DUP; else -> Answer.REFUSED_OTHER
    }

    /**
     * Step 2: spares with audio that no recorder holds and nobody writes. True when a spare was skipped only because it was written in the
     * last [RESCUE_QUIET_MS] (after a fast reboot the first pass often comes sooner than that after the capture died).
     */
    private fun rescueDisk(context: Context, heldByRecorder: Set<String>): Boolean {
        val dir = CallWatchSpares.dir(context)
        val now = System.currentTimeMillis()
        var quietSkipped = false
        CallWatchDisk.audioStems(dir).filter { it !in heldByRecorder }.forEach { stem ->
            val audio = File(dir, "$stem.audio")
            if (audio.length() <= 0L) return@forEach
            if (now - audio.lastModified() < RESCUE_QUIET_MS) { quietSkipped = true; return@forEach }
            runCatching { act(context, dir, stem, factsOnDisk(context, dir, stem, From.DISK), From.DISK) }
                .onFailure { log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(it))) }
        }
        return quietSkipped
    }

    /**
     * Fix round 2 N2: one more pass once the quiet rule has passed, so a recording left by a recorder that died just before (a fast reboot)
     * is not left waiting, unseen, for the next call. One queued at a time; the later pass never queues another (a spare still written
     * then is another host's live capture, which its own end reports).
     */
    private fun rescueLater(context: Context, svc: IRecorderService, gate: CallWatchGate) {
        if (!rescueQueued.compareAndSet(false, true)) return
        val waitMs = RESCUE_QUIET_MS + RESCUE_SLACK_MS
        log(context, SafeLine.of(CallWatchLines.CW_RESCUE_LATER, Arg.ms(waitMs)))
        later(waitMs) {
            rescueQueued.set(false)
            val now = com.baba.callvault.server.RecorderConnection.service ?: svc
            runCatching { synchronized(CallWatchAdoption) { runPass(context, now, if (now === svc) gate else CallWatchGate.forService(context, now), retry = true) } }
                .onFailure { log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(it))) }
        }
    }

    /** Step 3: every held call is judged again; the ones still held are counted. */
    private fun rejudgeHeld(context: Context) {
        val dir = heldDir(context)
        CallWatchDisk.audioStems(dir).forEach { stem ->
            runCatching { act(context, dir, stem, factsOnDisk(context, dir, stem, From.HELD), From.HELD) }
                .onFailure { log(context, SafeLine.of(CallWatchLines.CW_ADOPT_FAILED, Arg.cls(it))) }
        }
        val n = CallWatchDisk.heldCount(dir)
        if (n > 0) log(context, SafeLine.of(CallWatchLines.CW_HELD, Arg.count(n)))
    }

    /**
     * The facts file on disk. Unreadable or missing: the recording is still kept, judged as one that cannot be judged under a number rule
     * (so it is held, never published unjudged), and the gap is logged.
     */
    private fun factsOnDisk(context: Context, dir: File, stem: String, from: From): Map<String, String> {
        val f = File(dir, "$stem.facts")
        val text = runCatching { f.readText().take(CallWatchDisk.MAX_FACTS) }.getOrNull()
        return CallWatchAdoptPolicy.parseFacts(text?.lineSequence()?.firstOrNull()) ?: run {
            log(context, SafeLine.of(CallWatchLines.CW_ADOPT_UNREADABLE, Arg.code(from)))
            mapOf("id" to stem, "dir" to "unknown", "flags" to "rules_pending", "decision" to "none")
        }
    }

    /** Judge, then publish | delete | hold one recording whose files are `<stem>.*` in [dir]. Throws when it could not do what it decided. */
    private fun act(context: Context, dir: File, stem: String, facts: Map<String, String>, from: From) {
        val incoming = when (facts["dir"]) { "in" -> true; "out" -> false; else -> null }
        val start = facts["start_wall"]?.toLongOrNull()
        val row = if (start == null) RowRead.Missing(Why.NO_ROW) else findRow(context, start, incoming)
        val decision = CallWatchAdoptPolicy.decide(facts, judge(context, row), nowSettings(context))
        val direction = if (incoming == false) RecordingDirection.OUTGOING else RecordingDirection.INCOMING
        when (decision.result) {
            Result.DELETE -> deleteRecording(context, dir, stem, from)
            Result.HOLD -> if (dir != heldDir(context)) hold(context, dir, stem)
            Result.PUBLISH -> publish(context, dir, stem, facts, start ?: File(dir, "$stem.audio").lastModified(), direction, (row as? RowRead.Found)?.entry?.number)
        }
        if (from == From.HELD && decision.result == Result.HOLD) return // still held: counted once per pass, not one line each
        log(context, SafeLine.of(CallWatchLines.CW_ADOPT, Arg.code(decision.result), Arg.code(decision.why), Arg.code(direction), Arg.code(from)))
    }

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

    private fun publish(context: Context, dir: File, stem: String, facts: Map<String, String>, start: Long, direction: RecordingDirection, number: String?) {
        val codec = AudioSettingResolver.codec(facts["codec"]).value
        val name = RecordingFileNameFormatter.formatFileName(context, RecordingMetadata(rawPhoneNumber = number, direction = direction), codec, startedAt = Date(start))
        val trim = CallWatchTrim.apply(dir, stem, facts, trimMedia(context)) { log(context, SafeLine.of(CallWatchLines.CW_TRIM_FAILED, Arg.cls(it))) }
        if (trim == CallWatchTrim.Outcome.TRIMMED || trim == CallWatchTrim.Outcome.ALREADY) log(context, SafeLine.of(CallWatchLines.CW_TRIM, Arg.code(trim)))
        // A trimmed file no longer matches its journal (and was finalised by a normal stop): only an untrimmed one carries it.
        if (trim == CallWatchTrim.Outcome.NOT_ELIGIBLE || trim == CallWatchTrim.Outcome.FAILED) carryJournal(context, dir, stem, codec.mimeType)
        WaitingRecordings.adopt(context, File(dir, "$stem.audio"), name, codec.mimeType, WaitingRecordings.Kind.PHONE_CALL, finished = true, live = false, durable = true)
            ?: throw IllegalStateException("waiting storage refused")
        removeLeftovers(context, dir, stem, From.DISK)
        WaitingRecordingsWorker.schedule(context)
    }

    /**
     * Fix round 2 N2: the watch's AAC journal (`<stem>.journal`) is renamed to the name waiting storage moves with the audio
     * ([com.baba.callvault.media.journal.AacJournal.fileFor]), so a recording whose recorder died mid-call (an unfinalised MP4) can be
     * rebuilt from it. Only a journal that holds more than its preamble; a rename that fails is logged and the recording still goes.
     */
    private fun carryJournal(context: Context, dir: File, stem: String, mimeType: String) {
        if (!com.baba.callvault.media.journal.JournalFiles.isAac(mimeType)) return
        val journal = File(dir, "$stem.journal")
        if (journal.length() <= com.baba.callvault.media.journal.AacJournal.PREAMBLE_BYTES) return
        val target = com.baba.callvault.media.journal.AacJournal.fileFor(File(dir, "$stem.audio"))
        runCatching { java.nio.file.Files.move(journal.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
            .onFailure { log(context, SafeLine.of(CallWatchLines.CW_JOURNAL_FAILED, Arg.cls(it))) }
    }

    /**
     * The journal and facts left after the audio moved (our own files, no recording). Kept while a distribution freeze holds (nothing is
     * deleted on its own then); a part that could not be deleted is logged.
     */
    private fun removeLeftovers(context: Context, dir: File, stem: String, from: From) {
        if (com.baba.callvault.data.settings.DistributionFreeze.active(AppPreferences(context))) return
        val parts = CallWatchDisk.parts(dir, stem).drop(1)
        parts.forEach { it.delete() }
        val left = CallWatchDisk.remaining(parts)
        if (left > 0) log(context, SafeLine.of(CallWatchLines.CW_DELETE_FAILED, Arg.count(left), Arg.code(from)))
    }

    /** An excluded or skipped call is deleted, never published; while a distribution freeze holds, it is held instead (G09-A). */
    private fun deleteRecording(context: Context, dir: File, stem: String, from: From) {
        if (com.baba.callvault.data.settings.DistributionFreeze.active(AppPreferences(context))) {
            if (dir != heldDir(context)) hold(context, dir, stem)
            return
        }
        // A part that could not be deleted stays on disk and is logged (privacy: an excluded call must not linger unseen); the next pass
        // finds it again (a spare with audio is rescued, a held one re-judged) and deletes it then.
        val parts = CallWatchDisk.parts(dir, stem)
        parts.forEach { it.delete() }
        val left = CallWatchDisk.remaining(parts)
        if (left > 0) log(context, SafeLine.of(CallWatchLines.CW_DELETE_FAILED, Arg.count(left), Arg.code(from)))
    }

    private fun hold(context: Context, dir: File, stem: String) {
        val parts = CallWatchDisk.parts(dir, stem).filter { java.nio.file.Files.exists(it.toPath()) }
        if (!CallWatchDisk.moveInto(parts, heldDir(context))) throw IllegalStateException("hold move failed")
    }

    private fun log(context: Context, line: SafeLine) { runCatching { CallEndLog.record(context, line) } }
}

/** `listSpares()`'s answer (`v1;ids=<id>:<STATE>,...`): id → state; null when unreadable (another version, a refusal, malformed). */
object CallWatchSpareList {
    private val ID = Regex("[0-9a-f]{1,16}")
    private val STATES = setOf("ARMED", "TAKEN", "LIVE", "ENDED")

    fun parse(text: String?): Map<String, String>? {
        if (text == null || !text.startsWith("v1;ids=")) return null
        val body = text.removePrefix("v1;ids=")
        if (body.isEmpty()) return emptyMap()
        return runCatching {
            body.split(',').associate { e ->
                val (id, state) = e.split(':').also { require(it.size == 2 && ID.matches(it[0]) && it[1] in STATES) }
                id to state
            }
        }.getOrNull()
    }
}

/** The trim's media work on the phone: the length by MediaMetadataRetriever, the cut by [com.baba.callvault.data.clips.ClipCutter]. */
internal class AndroidTrimMedia(private val context: Context) : CallWatchTrim.Media {
    override fun durationMs(file: File): Long? = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(file.path)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } finally {
            runCatching { r.release() }
        }
    }.getOrNull()

    override fun cut(src: File, endMs: Long, out: File) {
        com.baba.callvault.data.clips.ClipCutter.cut(context, android.net.Uri.fromFile(src), com.baba.callvault.data.clips.ClipRange.of(0L, endMs, endMs), out)
    }
}
