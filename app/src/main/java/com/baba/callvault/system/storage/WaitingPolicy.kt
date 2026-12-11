/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.io.File

/** The rules for calls kept in CallVault's own storage while the recording folder is not usable (review N5). */
object WaitingPolicy {

    /**
     * The most waiting calls may take. 📐 1 GiB is about 17 hours of 128 kb/s AAC, or far more Opus: days of calls
     * for anyone, yet small enough not to fill a phone that nobody is watching. Calculated, not measured.
     */
    const val CAP_BYTES = 1L * 1024 * 1024 * 1024

    /** From here the alert warns that the cap is near (75 % of [CAP_BYTES]). */
    const val NEARLY_FULL_BYTES = CAP_BYTES / 4 * 3

    /** A new waiting call is refused when the phone's own storage has less free than this: the system needs it. */
    const val MIN_FREE_BYTES = 200L * 1024 * 1024

    /**
     * Below this a waiting file is a container header and holds no audio (BabApps #334, N1): the same bound the cut-off rescue
     * already uses, so one constant decides the question on both paths.
     */
    const val NO_AUDIO_BELOW_BYTES = CutOffRescuePolicy.NO_AUDIO_BELOW_BYTES

    /** The publisher's first retry: long enough for a cut-off waiting call to go quiet. */
    const val FIRST_RETRY_MS = CutOffRescuePolicy.QUIET_MS + 30_000L

    /** Its retries double up to this. */
    const val MAX_RETRY_MS = 60 * 60_000L

    /** After this many retries in a row it stops; the next trigger (app start, Home, a check, a call) starts again. */
    const val MAX_RETRIES = 12

    /** After this many retries, a call state that seems never to end (a stuck audio mode) no longer blocks a finished save. */
    const val IGNORE_CALL_AFTER_ATTEMPTS = 6

    fun retryDelayMs(attempt: Int): Long =
        (FIRST_RETRY_MS shl attempt.coerceIn(0, 20)).coerceAtMost(MAX_RETRY_MS).coerceAtLeast(FIRST_RETRY_MS)

    fun shouldRetry(attempt: Int): Boolean = attempt < MAX_RETRIES

    fun ignoreCallState(attempt: Int): Boolean = attempt >= IGNORE_CALL_AFTER_ATTEMPTS

    /**
     * A fresh "save now" (a folder picked, a call kept, the folder found usable) and the one pending retry are separate
     * unique works, each replacing its own kind (F4, merge gate 2026-11-20): a fresh run starts at once instead of
     * waiting behind a backed-off retry, and a late retry from an older run replaces the pending one instead of adding a
     * second chain. Runs never overlap: [WaitingPublisher.runExclusive].
     */
    fun workName(fresh: Boolean): String = if (fresh) "waiting_recordings_publish" else "waiting_recordings_retry"

    @Suppress("UNUSED_PARAMETER")
    fun workPolicy(fresh: Boolean): androidx.work.ExistingWorkPolicy = androidx.work.ExistingWorkPolicy.REPLACE

    /**
     * The retry count is kept across fresh runs until one needs no retry, so [ignoreCallState] can be reached; and starts
     * again when the retries stop ([MAX_RETRIES]), for the next trigger.
     */
    fun attemptAfterRun(attempt: Int, retryLater: Boolean): Int =
        if (retryLater && shouldRetry(attempt)) attempt + 1 else 0

    enum class Admission { OK, FULL, NO_SPACE }

    enum class Level { NORMAL, NEARLY_FULL, FULL }

    enum class Publish {
        /** Save it to the folder now. */
        NOW,

        /** It may still be being written: look again later. */
        WAIT,

        /** It holds no audio: remove it. */
        DISCARD_EMPTY,

        /** A recovery was tried and its note could not be written (T1 row 10): left in place, never deleted; retried next run. */
        LEAVE,

        /** No readable note, but the note temp a kill left decodes (T1 row 7). */
        RECOVER_FROM_TMP,

        /** No readable note, but the staging note `adopt` left names this file (T1 row 8). */
        RECOVER_FROM_STAGING_NOTE,

        /** No readable note and nothing that names it: a note from the file itself (T1 row 9). */
        RECOVER_FROM_FILE,
    }

    /** Whether a new call may be kept, given what waits already and the phone's free space. */
    fun admit(totalBytes: Long, freeBytes: Long): Admission = when {
        totalBytes >= CAP_BYTES -> Admission.FULL
        freeBytes in 0 until MIN_FREE_BYTES -> Admission.NO_SPACE
        else -> Admission.OK
    }

    fun level(totalBytes: Long): Level = when {
        totalBytes >= CAP_BYTES -> Level.FULL
        totalBytes >= NEARLY_FULL_BYTES -> Level.NEARLY_FULL
        else -> Level.NORMAL
    }

    /**
     * What to do with one waiting recording once the folder is usable. A recording whose call finished
     * ([finished]) goes at once. One without that mark was cut off (the app was killed mid-call) and follows the
     * cut-off rescue's rule: only when no call is up and it has been quiet for [CutOffRescuePolicy.QUIET_MS].
     * A recording still owned by a live call in this process ([live]) is never touched.
     */
    /**
     * T1 (G16 §2.3), first match wins. [sizeBytes] null: reading it threw (UNKNOWN → WAIT, row 11). A file with no readable note is
     * recovered (rows 7-9) or, empty, discarded (row 6); it is never left for ever. [tmpNote] / [stagingNote]: a usable note temp
     * or orphaned staging note exists for it.
     */
    fun publishDecision(
        hasNote: Boolean, sizeBytes: Long?, finished: Boolean, ageMs: Long, callActive: Boolean, live: Boolean,
        tmpNote: Boolean = false, stagingNote: Boolean = false,
    ): Publish = when {
        live -> Publish.WAIT
        !finished && (callActive || ageMs < CutOffRescuePolicy.QUIET_MS) -> Publish.WAIT
        sizeBytes == null -> Publish.WAIT
        // A file with a note is judged by the shared bound; one without keeps the old rule (empty only), as the rescue path never deletes a noteless file.
        sizeBytes <= 0L || (hasNote && sizeBytes < NO_AUDIO_BELOW_BYTES) -> Publish.DISCARD_EMPTY
        hasNote -> Publish.NOW
        tmpNote -> Publish.RECOVER_FROM_TMP
        stagingNote -> Publish.RECOVER_FROM_STAGING_NOTE
        else -> Publish.RECOVER_FROM_FILE
    }
}

/**
 * The note beside a waiting recording: the [StagingNote] (same format, so the orphan check reads its start time)
 * plus when the call finished (its after-call steps done) and what the steps at saving time need ([Extras]). The
 * folder field is informational only: a waiting call is saved to whichever folder is set when it is published.
 */
data class WaitingNote(val note: StagingNote, val finishedAt: Long?, val extras: Extras? = null) {

    /**
     * What saving needs that the name does not say: the keep-or-delete question differs for app calls ([isVoip]), the
     * details file names the near channel of an app-call mix ([appCallMix]) and an app call's [direction] token.
     */
    data class Extras(val isVoip: Boolean, val appCallMix: Boolean, val direction: String?)

    fun encode(): String = note.copy(extra = note.extra - KEYS).encode() + (finishedAt?.let { "\nfinished=$it" } ?: "") +
        (extras?.let { "\nvoip=${it.isVoip}\nmix=${it.appCallMix}" + (it.direction?.let { d -> "\ndir=$d" } ?: "") } ?: "")

    companion object {
        /** This class's own keys, kept out of the staging note's extras so they are never written twice. */
        private val KEYS = setOf("finished", "voip", "mix", "dir")

        fun decode(text: String): WaitingNote? {
            val decoded = StagingNote.decode(text) ?: return null
            val note = decoded.copy(extra = decoded.extra - KEYS)
            fun field(key: String) = text.lineSequence().firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
            val voip = field("voip")?.toBooleanStrictOrNull()
            val extras = voip?.let { Extras(it, field("mix")?.toBooleanStrictOrNull() ?: false, field("dir")?.takeIf { d -> d.isNotBlank() }) }
            return WaitingNote(note, field("finished")?.toLongOrNull(), extras)
        }

        fun read(recording: File): WaitingNote? =
            StagingNote.fileFor(recording).takeIf { it.exists() }?.let { runCatching { decode(it.readText()) }.getOrNull() }

        /** Atomic (temp, fsync, rename); unknown keys travel in [StagingNote.extra]. Throws when the note could not be written. */
        fun write(recording: File, note: WaitingNote, durable: Boolean) =
            check(StagingNote.writeAtomically(StagingNote.fileFor(recording), note.encode(), durable)) { "the note could not be written" }
    }
}
