/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.net.Uri
import com.baba.callvault.system.diagnostics.CallEndLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Saves the calls kept in [WaitingRecordings] into the recording folder once it is usable again (review N5): under
 * the name each was recorded with, with its library entry, then handed on like any finished call (transcription when
 * it is on after calls, the waveform, the Drive copy when one is set up).
 *
 * The decisions per file are [WaitingPolicy.publishDecision]. Audio is never deleted unless it was saved or holds
 * nothing; a save that fails leaves the file for the next run. Everything that happens to a file goes to the
 * always-on log.
 */
object WaitingPublisher {

    interface Env {
        val files: List<File>
        val now: Long
        /** Why the recording folder is not usable now, or null when it is. */
        fun folderProblem(): String?
        fun callActive(): Boolean
        /** Creates the file in the folder and fills it; the new document and the name the provider gave it. */
        fun publish(file: File, name: String, mimeType: String): Pair<Uri, String>?
        /**
         * What a finished call gets before its library entry: the details file, and the keep-or-delete hold. Returns
         * whether the call is held for the user's answer.
         */
        suspend fun beforeCatalog(name: String, uri: Uri, mimeType: String, note: WaitingNote): Boolean
        /** The library entry; the failure, or null when it was written. */
        suspend fun catalog(name: String, uri: Uri, bytes: Long, startedAt: Long): Throwable?
        /**
         * The one after-save step (G16 §2.1, [SavedCallSteps]): a finished call gets transcription, waveform and the Drive copy
         * (while held only the waveform and the question); a cut-off gets all of it plus its length and health record, never a
         * question.
         */
        suspend fun afterSaved(saved: SavedCallSteps.Saved)
        /**
         * G02-E §5b.2: an unfinished waiting file that does not play goes to the serial repair worker. This only writes the on-disk
         * pending state and kicks the worker (it never repairs, never in place); returns the raw's repair state after the call
         * (`pending`, or a state awaiting the user). Default: nothing queued (tests).
         */
        fun enqueueRepair(file: File): String? = null

        /** One always-on line. */
        fun record(line: String)

        /** The staging directory, for T1 row 8's orphaned staging note; null when there is none (tests). */
        val stagingDir: File? get() = null

        /** The phone's zone, for a recovered note's name. */
        val zone: java.time.ZoneId get() = java.time.ZoneId.systemDefault()
    }

    private fun notelessWaiting(env: Env): List<File> = env.files.filter { WaitingNote.read(it) == null }

    /** What a document already in the folder under a candidate name is, to a waiting call about to be saved. */
    enum class Existing {
        /** Nothing there: save under this name. */
        NONE,

        /** Our own earlier save (killed before the private copy was removed): same name, same non-zero size. */
        ALREADY_SAVED,

        /** Something else, or something we cannot measure: never replaced, never trusted; try the next name. */
        OTHER_NAME,
    }

    /**
     * Second review 2026-11-20 (B1, B2): an existing document is ours only when its size is known, non-zero and equal to
     * ours. A 0-byte or unmeasurable one (a failed earlier write that could not be removed, a provider that will not
     * say) taken as "saved" would delete the only real audio; one of another size may be another call or the user's
     * own file, and is never deleted.
     */
    fun existing(existingSize: Long?, ourSize: Long): Existing = when {
        existingSize == null -> Existing.NONE
        existingSize > 0L && existingSize == ourSize -> Existing.ALREADY_SAVED
        else -> Existing.OTHER_NAME
    }

    /** [name], then "name (1).ext", "name (2).ext", …, as a provider numbers a clash. */
    fun candidates(name: String): Sequence<String> {
        val dot = name.lastIndexOf('.').takeIf { it > 0 }
        val base = dot?.let { name.substring(0, it) } ?: name
        val ext = dot?.let { name.substring(it) } ?: ""
        return sequenceOf(name) + (1..MAX_NUMBERED).asSequence().map { "$base ($it)$ext" }
    }

    private const val MAX_NUMBERED = 999

    /** The first of [candidates] not [taken]. */
    fun freeName(name: String, taken: (String) -> Boolean): String = candidates(name).firstOrNull { !taken(it) } ?: name

    /**
     * The name to save under: the first candidate that is free, or the one that already holds our earlier save
     * ([alreadySaved]). Null when every candidate is taken by something else.
     */
    fun choose(name: String, ourSize: Long, sizeOf: (String) -> Long?): Pair<String, Boolean>? {
        candidates(name).forEach { candidate ->
            when (existing(sizeOf(candidate), ourSize)) {
                Existing.NONE -> return candidate to false
                Existing.ALREADY_SAVED -> return candidate to true
                Existing.OTHER_NAME -> Unit
            }
        }
        return null
    }

    /**
     * [choose], with a folder lookup that throws read as "unknown" (third review 2026-11-20, F1): logged, and null, so
     * the call is kept privately and tried again later. Never read as a free name, which could rename the partial onto
     * a file that exists.
     */
    fun chooseOrNull(name: String, ourSize: Long, sizeOf: (String) -> Long?, log: (String) -> Unit): Pair<String, Boolean>? =
        runCatching { choose(name, ourSize, sizeOf) }
            .onFailure { log("looking up '$name' in the folder failed (${CallEndLog.describe(it)}); keeping the call for later") }
            .getOrNull()

    /** The name the provider reports for a saved document, or the one asked for when it reports none. */
    fun nameFromProvider(reported: String?, asked: String): String = reported?.takeIf { it.isNotBlank() } ?: asked

    /** @param retryLater something is still in use or failed: look again later. */
    data class Result(val saved: Int, val retryLater: Boolean)

    private val runLock = kotlinx.coroutines.sync.Mutex()

    /**
     * [run], one at a time in this process (merge gate 2026-11-20): a save cannot be cancelled, so a fresh trigger could
     * start a second run on the same files (a duplicate "name (1)" or a second library entry). The second run waits,
     * and [env] is built only once it has the lock, so it lists the waiting files again and skips those already saved.
     * [after] runs under the same lock, so the retry decision of one run is never overtaken by another.
     */
    suspend fun runExclusive(
        env: () -> Env,
        notes: () -> List<File> = { emptyList() },
        ignoreCallState: (Int) -> Boolean = { false },
        attempt: () -> Int = { 0 },
        after: (Result) -> Unit = {},
    ): Result = runLock.withLock {
        val result = run(env(), notes(), ignoreCallState(attempt()))
        after(result)
        result
    }

    /** @param ignoreCallState a call state that seemed never to end has blocked enough retries (S6): save finished calls anyway. */
    suspend fun run(env: Env, notes: List<File> = emptyList(), ignoreCallState: Boolean = false): Result {
        // A note whose recording is gone (a call whose start was abandoned) holds nothing.
        notes.filter { it.name.endsWith(StagingNote.SUFFIX) && !File(it.parentFile, it.name.removeSuffix(StagingNote.SUFFIX)).exists() }
            .forEach { runCatching { it.delete() } }
        if (env.files.isEmpty()) return Result(0, retryLater = false)
        // No provider query while a call is up (review 2026-11-20): look again once it is over.
        val callActive = env.callActive()
        if (callActive && !ignoreCallState) return Result(0, retryLater = true)
        if (callActive) env.record("the call state has looked busy through several retries; saving finished waiting calls anyway")
        val problem = env.folderProblem()
        if (problem != null) return Result(0, retryLater = false)
        var saved = 0
        var retry = false
        env.files.forEach { file ->
            when (one(env, file, callActive)) {
                Outcome.SAVED -> saved++
                Outcome.RETRY -> retry = true
                Outcome.DONE -> Unit
            }
        }
        return Result(saved, retry)
    }

    private enum class Outcome { SAVED, RETRY, DONE }

    /** Files already said to be unplayable in this process, so the line is written once per file, not every run. */
    private val unplayableLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Files whose recovered note could not be written, so the line is written once per file per process (T1 row 10). */
    private val recoverFailLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private suspend fun one(env: Env, file: File, callActive: Boolean): Outcome {
        val waitingNote = WaitingNote.read(file)
        // A size that cannot be read is unknown (row 11): never "empty", never "audio"; look again later.
        val bytes: Long? = runCatching { java.nio.file.Files.size(file.toPath()) }
            .onFailure { env.record("waiting recording ${CallEndLog.safeName(file.name)}: its size could not be read (${it.javaClass.simpleName}); looked at again later") }
            .getOrNull()
        val noNote = waitingNote == null
        val decision = WaitingPolicy.publishDecision(
            hasNote = !noNote,
            sizeBytes = bytes,
            finished = waitingNote?.finishedAt != null,
            ageMs = env.now - file.lastModified(),
            callActive = callActive,
            live = LiveStagingFiles.isLive(file),
            tmpNote = noNote && WaitingRecovery.tmpNote(file) != null,
            stagingNote = noNote && WaitingRecovery.orphanStagingNote(file, env.stagingDir, notelessWaiting(env)) != null,
        )
        return when (decision) {
            WaitingPolicy.Publish.WAIT -> Outcome.RETRY
            WaitingPolicy.Publish.LEAVE -> Outcome.DONE
            WaitingPolicy.Publish.DISCARD_EMPTY -> {
                StagingNote.deleteWithNote(file)
                env.record(
                    "waiting recording ${CallEndLog.safeName(file.name)} holds no audio; removed" + if (noNote) " (it had no readable note)" else "",
                )
                Outcome.DONE
            }
            WaitingPolicy.Publish.RECOVER_FROM_TMP, WaitingPolicy.Publish.RECOVER_FROM_STAGING_NOTE, WaitingPolicy.Publish.RECOVER_FROM_FILE -> {
                val others = env.files.filter { it.absolutePath != file.absolutePath }.mapNotNull { WaitingNote.read(it)?.note?.fileName }.toSet()
                val recovered = WaitingRecovery.recover(file, decision, others, env.stagingDir, notelessWaiting(env), env.zone)
                if (recovered == null) {
                    if (recoverFailLogged.add(file.absolutePath)) {
                        env.record("waiting recording ${CallEndLog.safeName(file.name)} has no note and could not write a recovered note; left in place, not deleted, tried again next run")
                    }
                    return Outcome.RETRY
                }
                env.record(
                    "waiting: recovered a recording with no note: ${CallEndLog.safeName(recovered.name)} fmt=${recovered.format} from=${recovered.source.tag}",
                )
                Outcome.RETRY // the next pass decides it by rows 4-5, like any waiting call
            }
            WaitingPolicy.Publish.NOW -> {
                // Round 4 (B3-1, M3): an unfinished file (a cut-off, a crash partial, an app call whose finish was never confirmed) is
                // saved to the folder only when it plays. One that does not is kept here, never published and never deleted.
                if (waitingNote?.finishedAt == null && !com.baba.callvault.services.recording.PlayableFile.check(file)) {
                    // G02-E §5b.2 (B3-1, durable): queued for the serial repair worker, which publishes a repaired copy itself; this
                    // file is LEFT here, never published as it is and never deleted. A raw awaiting the user (failed, unverified,
                    // partial) stays until the user acts on the Home card.
                    val state = com.baba.callvault.utils.runCatchingSuspend { env.enqueueRepair(file) }
                        .onFailure { env.record("queueing ${CallEndLog.safeName(file.name)} for repair failed: ${CallEndLog.describe(it)}; kept here") }
                        .getOrNull()
                    if (unplayableLogged.add(file.absolutePath)) {
                        env.record("waiting recording ${file.name} does not play (it was not finished); kept here, not saved to the folder; repair state ${state ?: "not queued"}")
                    }
                    return Outcome.DONE
                }
                save(env, file, waitingNote!!, bytes!!)
            }
        }
    }

    /** The recording's start, or null when the only start known is the file's mtime (a recovered note: H-9). */
    private fun recordingStart(note: StagingNote): Long? =
        note.startedAtMillis.takeUnless { note.extra[WAITING_STARTED_FROM] == "mtime" }

    private const val WAITING_STARTED_FROM = "started_from"

    private suspend fun save(env: Env, file: File, waiting: WaitingNote, bytes: Long): Outcome = withContext(NonCancellable) {
        val note = waiting.note
        val published = runCatching { env.publish(file, note.fileName, note.mimeType) }.getOrNull()
        if (published == null) {
            env.record("could not save the waiting call ${CallEndLog.safeName(note.fileName)} into the folder; kept for the next try")
            return@withContext Outcome.RETRY
        }
        val (uri, name) = published
        // A hold that cannot be set keeps the call, as on the normal path (AfterCallDecision.tryHold).
        // No call identity (a cut-off: the app was killed mid-call, or the rescue handed it over): saved like the rescue
        // saves one, with no details file and no keep-or-delete question (second review 2026-11-20, S5).
        val held = if (waiting.extras == null) false else runCatching { env.beforeCatalog(name, uri, note.mimeType, waiting) }
            .onFailure { env.record("details file or keep-or-delete hold for ${CallEndLog.safeName(name)} failed: ${CallEndLog.describe(it)}") }
            .getOrDefault(false)
        val failure = runCatching { env.catalog(name, uri, bytes, note.startedAtMillis) }.getOrElse { it }
        val cutAt = file.lastModified()
        val removed = StagingNote.deleteWithNote(file)
        env.record(
            "waiting call saved into the folder: ${CallEndLog.safeName(name)} size=$bytes bytes" +
                (failure?.let { "; library entry FAILED: ${CallEndLog.describe(it)}" } ?: "") +
                (if (removed) "" else "; its private copy could not be removed"),
        )
        // N2-028 / #193 (G16 §2.1): a cut-off (no call identity) gets the same after-save step as the rescue gives one: details
        // file, transcription, waveform, length, health record and notice, and the Drive copy last; never the question.
        val saved = if (waiting.extras == null) {
            SavedCallSteps.Saved(
                name, uri, note.mimeType, bytes, startedAt = recordingStart(note), kind = SavedCallSteps.Kind.CUT_OFF, held = false,
                cut = SavedCallSteps.CutFacts(cutAt, note.orphanStop == OrphanStop.CALL_ENDED, note.ranOnSeconds, note.appCall),
            )
        } else {
            SavedCallSteps.Saved(name, uri, note.mimeType, bytes, recordingStart(note), SavedCallSteps.Kind.FINISHED, held, cut = null)
        }
        try {
            env.afterSaved(saved)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            env.record("after-save steps for ${CallEndLog.safeName(name)} failed: ${e.javaClass.simpleName}")
        }
        Outcome.SAVED
    }
}
