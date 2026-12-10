/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The after-call quiet tail of a watch recording (rv-callwatch-fix1 §7(a)): a watch session stops 35 s after the carrier signals went
 * quiet, so its file ends with about 35 s of nothing. Before a recording is published it is cut to end 2 s after the hang-up, by a frame
 * copy (no re-encode). Only for a session that ended on the quiet rule after a pushed IDLE (`end_cause=idle`) with a tail of 5–60 s;
 * never for backstop, cap, unreadable or new-edge ends.
 *
 * Crash-safe and done once: the cut goes to `<stem>.cut` and is checked; then the marker `<stem>.trim` (naming the call's start) is
 * written and synced; only then the cut replaces the audio by an atomic rename. A marker for this call means it was already trimmed (or
 * about to be): never cut twice. Any failure leaves the audio as it was, and the recording is published untrimmed.
 */
object CallWatchTrim {
    const val MIN_TAIL_MS = 5_000L
    const val MAX_TAIL_MS = 60_000L
    /** How much of the tail is kept after the hang-up. */
    const val KEEP_AFTER_HANGUP_MS = 2_000L
    const val MIN_LEFT_MS = 1_000L
    /** How far the cut's own length may be from the cut point (a frame copy ends on a frame edge). */
    const val CHECK_SLACK_MS = 1_000L

    /** The media work, behind an interface so the rule and the file swap are tested on plain files. */
    interface Media {
        /** The audio's length, or null when it cannot be read. */
        fun durationMs(file: File): Long?

        /** Copies the first [endMs] of [src] into [out], frame by frame; throws when it cannot. */
        fun cut(src: File, endMs: Long, out: File)
    }

    /** What happened, for the always-on line. */
    enum class Outcome { TRIMMED, NOT_ELIGIBLE, ALREADY, FAILED }

    /** The tail after the hang-up: the recorder's `tail_ms`, else `end_wall - idle_at` from the facts; null when neither is there. */
    fun tailMs(facts: Map<String, String>): Long? {
        facts["tail_ms"]?.toLongOrNull()?.let { return it }
        val end = facts["end_wall"]?.toLongOrNull() ?: return null
        val idle = facts["idle_at"]?.toLongOrNull() ?: return null
        return end - idle
    }

    /** Where to cut a recording of [durationMs], or null when it is not trimmed. */
    fun cutPoint(facts: Map<String, String>, durationMs: Long): Long? {
        if (facts["end_cause"] != "idle") return null
        val tail = tailMs(facts) ?: return null
        if (tail !in MIN_TAIL_MS..MAX_TAIL_MS) return null
        val at = durationMs - (tail - KEEP_AFTER_HANGUP_MS)
        return at.takeIf { it >= MIN_LEFT_MS }
    }

    /** Trims `<stem>.audio` in [dir] when eligible. [onFailure] gets the failure's class for the log. Never throws. */
    fun apply(dir: File, stem: String, facts: Map<String, String>, media: Media, onFailure: (Throwable) -> Unit): Outcome {
        val audio = File(dir, "$stem.audio")
        val cut = File(dir, "$stem.cut")
        val marker = File(dir, "$stem.trim")
        val callKey = facts["start_wall"] ?: facts["id"] ?: stem
        return try {
            // A missing marker reads as null (FileNotFoundException): no trim done for this call yet.
            if (runCatching { marker.readText().trim() }.getOrNull() == callKey) return Outcome.ALREADY
            if (facts["end_cause"] != "idle" || tailMs(facts) == null) return Outcome.NOT_ELIGIBLE
            val duration = media.durationMs(audio) ?: throw IllegalStateException("duration unreadable")
            val at = cutPoint(facts, duration) ?: return Outcome.NOT_ELIGIBLE
            cut.delete()
            media.cut(audio, at, cut)
            val got = media.durationMs(cut) ?: throw IllegalStateException("cut duration unreadable")
            check(kotlin.math.abs(got - at) <= CHECK_SLACK_MS) { "cut length off" }
            writeSynced(marker, callKey)
            Files.move(cut.toPath(), audio.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            Outcome.TRIMMED
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            runCatching { cut.delete() }
            onFailure(t)
            Outcome.FAILED
        }
    }

    private fun writeSynced(file: File, text: String) {
        java.io.FileOutputStream(file).use { out ->
            out.write(text.toByteArray())
            out.fd.sync()
        }
    }
}
