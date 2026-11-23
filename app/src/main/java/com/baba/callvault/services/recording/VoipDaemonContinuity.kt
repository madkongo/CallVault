/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.IBinder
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

        init {
            // An already-dead binder cannot be linked: that is not a death DURING this call, so it is not noted.
            runCatching { binder.linkToDeath(recipient, 0) }
        }

        /** When the start binder died (same clock as [startedAtMs]), or null while it has not. Counted once. */
        fun diedAtMs(): Long? = diedAt.get().takeIf { it != NOT_DIED }

        fun isFor(other: IBinder?): Boolean = other != null && other === binder

        fun close() {
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }

        private companion object {
            const val NOT_DIED = Long.MIN_VALUE
        }
    }

    /** What the end of the call concludes about the recorder, the far side and the length. */
    data class EndVerdict(val daemonDied: Boolean, val farHeard: Boolean, val recordedMs: Long?, val diedAfterStartMs: Long?)

    /**
     * Only a death noted BEFORE the call ended counts; one after it (OnePlus kills the recorder on screen changes)
     * leaves a complete file alone. After a death the new recorder is not asked about the far side and the length is
     * capped by when the recorder died: its capture could not run past that.
     */
    fun atEnd(
        diedAtMs: Long?,
        startedAtMs: Long?,
        callEndedAtMs: Long,
        wallRecordedMs: Long?,
        readFarHeard: () -> Boolean?,
    ): EndVerdict {
        if (diedAtMs == null || diedAtMs >= callEndedAtMs) {
            return EndVerdict(false, readFarHeard() ?: true, wallRecordedMs, null)
        }
        val afterStart = startedAtMs?.let { (diedAtMs - it).coerceAtLeast(0L) }
        val recorded = afterStart?.let { minOf(it, wallRecordedMs ?: it) } ?: wallRecordedMs
        return EndVerdict(true, true, recorded, afterStart)
    }

    fun deathLine(diedAfterStartMs: Long?, wallRecordedMs: Long?, fileBytes: Long?): String =
        "app call: the recorder died during the app call, ${diedAfterStartMs?.let { "$it ms after the start" } ?: "at an unknown time"}; " +
            "the recording is cut where it died (an app call cannot be continued) and the far side is not judged; " +
            "recorded(wall)=${wallRecordedMs ?: "?"} ms file=${fileBytes?.let { "$it bytes" } ?: "?"}"

    /** Carrier path: the recorder the recording started on is gone, or has been replaced by another. */
    fun recorderLost(startBinder: IBinder?, current: IBinder?, pingAlive: Boolean): Boolean =
        current == null || !pingAlive || (startBinder != null && startBinder !== current)
}
