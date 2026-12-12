/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.FailureText
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines
import com.baba.callvault.utils.safelog.templates.VoipLines
import android.os.IBinder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Whether the recorder that started an app call died DURING it (review C32).
 *
 * An app call cannot be continued on a new recorder (VoIP arming cannot be retried), so this only SAYS what
 * happened. Before it, a recorder killed mid-call and relaunched in under a second answered "far party heard: no"
 * from its empty session, the cut file was labelled "only your side was recorded", and the other app was blamed.
 *
 * The death is NOTED WHEN IT HAPPENS, by a death link on the very binder the call started on, with the time. It is
 * never read from "is that binder alive now" at the end: OnePlus kills the recorder on screen changes, so a recorder
 * dying just after hang-up, before the end runs, would label a complete file as died (the dropped first attempt).
 */
object VoipDaemonContinuity {

    /** Watches the one binder a recording started on. [close] when the call is over. */
    class StartBinderWatch(
        private val binder: IBinder,
        val startedAtMs: Long,
        private val now: () -> Long,
    ) {
        private val diedAt = AtomicLong(NOT_DIED)

        // Linked to the start binder itself, so the death is caught whatever order the connection layers report it
        // in (the holder may already have dropped its reference), and a newer binder's death is not ours.
        private val recipient = IBinder.DeathRecipient { diedAt.compareAndSet(NOT_DIED, now()) }

        /** False when the death link could not be made: the call then has no death watch, and says so. */
        var linked: Boolean = false
            private set

        /** Why the link failed, when it did. */
        var linkFailure: String? = null
            private set

        /** The link's failure itself, for the typed line (its class and place are said, never its message). */
        var linkError: Throwable? = null
            private set

        init {
            // An already-dead binder cannot be linked. That is not a death DURING this call, so it is not noted as
            // one, but it is reported: a silent failure here would switch the detection off without a trace.
            runCatching { binder.linkToDeath(recipient, 0) }
                .onSuccess { linked = true }
                .onFailure {
                    linkError = it
                    linkFailure = FailureText.describe(it)
                }
        }

        /**
         * When the start binder died (same clock as [startedAtMs]), or null while it has not. Counted once. This is
         * the time the death callback was DELIVERED, which is never earlier than the death: biased late, which is the
         * safe side (a late stamp can only turn a "died" into a healthy label, never the reverse).
         */
        fun diedAtMs(): Long? = diedAt.get().takeIf { it != NOT_DIED }

        fun isFor(other: IBinder?): Boolean = other != null && other === binder

        private val closed = AtomicBoolean(false)

        /** Idempotent. Unlinking a recipient that is not linked (or whose binder died) throws; that is fine here. */
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            if (linked) runCatching { binder.unlinkToDeath(recipient, 0) }
        }

        private companion object {
            const val NOT_DIED = Long.MIN_VALUE
        }
    }

    /** What the end of the call concludes about the recorder, the far side and the length. */
    data class EndVerdict(
        val daemonDied: Boolean, val farHeard: Boolean, val recordedMs: Long?, val diedAfterStartMs: Long?,
        /** The encoded file's own length when it was measured (only after a death), the evidence behind the verdict. */
        val encodedMs: Long? = null,
        /** The start host itself answered the far-side question (true or false): the far side is not a guess. */
        val farMeasured: Boolean = false,
    )

    /**
     * How long before the first sign of the ending a death still counts as "before the end". OnePlus kills the recorder
     * on the screen change at hang-up, which can land at, or just before, the audio-mode change that is our first sign
     * of the end; a death inside this window falls back to the healthy label (the safe side: a complete file is never
     * labelled died).
     */
    const val END_GRACE_MS = 2_000L

    /** How much shorter than the call the encoded file may be before it counts as cut (encoder and clock slack). */
    const val FILE_SHORT_TOLERANCE_MS = 1_500L

    /**
     * Whether the host asked about the far side now is the one the call ran on: a watch exists, no death was noted
     * on its binder, and it is still the recorder the app holds. A relaunched host answers from an empty session, so
     * its "far party heard: no" is never evidence about this call.
     */
    fun hostIsStartHost(watch: StartBinderWatch?, current: IBinder?): Boolean =
        watch != null && watch.diedAtMs() == null && watch.isFor(current)

    /**
     * "Stopped early" and "may the far side be judged" are separate questions. Stopped early: a death was noted AND the
     * encoded file is shorter than the call by more than [FILE_SHORT_TOLERANCE_MS] ([readEncodedMs], read only after
     * a death); when the file cannot be measured the verdict is unknown (the grace window no longer decides). The far side is asked of the host only when it is the start
     * host and nothing died; in every other case it is unknown, which reads as heard (no blame).
     */
    fun atEnd(
        diedAtMs: Long?,
        startedAtMs: Long?,
        endSeenAtMs: Long,
        wallRecordedMs: Long?,
        startHostIsCurrent: Boolean,
        readFarHeard: () -> Boolean?,
        readEncodedMs: () -> Long? = { null },
    ): EndVerdict {
        if (diedAtMs == null) {
            val asked = if (startHostIsCurrent) readFarHeard() else null
            return EndVerdict(false, asked ?: true, wallRecordedMs, null, farMeasured = asked != null)
        }
        // A death was noted. "Stopped early" needs BOTH: the death more than [END_GRACE_MS] before the first sign of the
        // end (OnePlus kills the recorder at hang-up, which must never read as early), AND, when the file can be
        // measured (read only now, so a healthy call pays nothing), the file short of the call's length up to that sign.
        // The wall clock is taken after the end debounce, so the call length is capped by [endSeenAtMs] - start. A
        // complete file is never "stopped early". A file that cannot be measured (AAC/MP4 with no moov after a SIGKILL)
        // leaves the death time alone to decide, as before.
        val deathBeforeEnd = diedAtMs < endSeenAtMs - END_GRACE_MS
        val encoded = readEncodedMs()?.takeIf { it > 0L }
        val callLengthMs = listOfNotNull(wallRecordedMs, startedAtMs?.let { endSeenAtMs - it }).minOrNull()
        val fileShort = if (encoded != null && callLengthMs != null) encoded < callLengthMs - FILE_SHORT_TOLERANCE_MS else true
        if (!(deathBeforeEnd && fileShort)) return EndVerdict(false, true, wallRecordedMs, null, encoded)
        val afterStart = startedAtMs?.let { (diedAtMs - it).coerceAtLeast(0L) }
        val recorded = encoded ?: (afterStart?.let { minOf(it, wallRecordedMs ?: it) } ?: wallRecordedMs)
        return EndVerdict(true, true, recorded, afterStart, encoded)
    }

    /**
     * The earliest sign that a call is ending (the audio mode left call mode, or the call-voice audio went), kept until
     * the call really ends or goes on. The first mark wins; [clear] when the call continues.
     */
    class EndSeenStamp(private val now: () -> Long) {
        private val at = AtomicLong(NONE)
        fun mark() { at.compareAndSet(NONE, now()) }
        fun clear() { at.set(NONE) }
        fun value(): Long? = at.get().takeIf { it != NONE }

        /** Reads the stamp and clears it, so it can only belong to the call that is ending now. */
        fun take(): Long? = at.getAndSet(NONE).takeIf { it != NONE }
        private companion object { const val NONE = Long.MIN_VALUE }
    }

    fun deathLine(diedAfterStartMs: Long?, wallRecordedMs: Long?, fileBytes: Long?, encodedMs: Long? = null): String =
        deathSafeLine(diedAfterStartMs, wallRecordedMs, fileBytes, encodedMs).render()

    /** [deathLine] as a typed line (#484 R2): the times and the size carry their unit, an unknown one reads as it always did. */
    fun deathSafeLine(diedAfterStartMs: Long?, wallRecordedMs: Long?, fileBytes: Long?, encodedMs: Long? = null): SafeLine {
        fun word(t: VoipLines) = Arg.line(SafeLine.of(t))
        return SafeLine.of(
            VoipLines.DEATH_LINE,
            diedAfterStartMs?.let { Arg.line(SafeLine.of(VoipLines.DEATH_AFTER_START, Arg.ms(it))) } ?: word(VoipLines.DEATH_UNKNOWN_TIME),
            wallRecordedMs?.let { Arg.ms(it) } ?: word(VoipLines.ID_UNKNOWN_PKG),
            fileBytes?.let { Arg.line(SafeLine.of(DecisionLines.VOIP_VALUE_BYTES, Arg.bytes(it))) } ?: word(VoipLines.ID_UNKNOWN_PKG),
            encodedMs?.let { Arg.line(SafeLine.of(DecisionLines.VOIP_VALUE_MS, Arg.ms(it))) } ?: word(VoipLines.CO_WORD_UNMEASURED),
        )
    }

    /** Carrier path: the recorder the recording started on is gone, or has been replaced by another. */
    fun recorderLost(startBinder: IBinder?, current: IBinder?, pingAlive: Boolean): Boolean =
        current == null || !pingAlive || (startBinder != null && startBinder !== current)
}
