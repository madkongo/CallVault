/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The start of one app call episode: read, confirm a skip, watch a skip (G03-A, BabApps #433 §2.3, H1, N2, R3-1, M4).
 *
 * Pure: it says what to do; [VoipStartWorker] does it on its one thread. [V] is the identity read.
 *
 * - R1 that is not a skip candidate proceeds at once (record, or the prompt for "Ask me").
 * - R1 a skip candidate for P opens NOTHING (N2: no capture while confirming, so the user is never muted in the excluded
 *   app's call). R2 is taken at the first audio change, or after [confirmDelayMs] with no change, whichever comes first
 *   (R3-1). A change that arrives while R1 is still being read makes R2 run the moment R1 returns.
 * - R2 a skip candidate for the same P skips, and the skip-watch begins; anything else proceeds.
 * - Skip-watch (H1.3): every audio change is read at once; changes during a read coalesce into exactly one re-read when it
 *   returns (M4). A [heartbeatMs] heartbeat backs it up. Any read that is not a skip candidate for P reverses the skip.
 */
internal class StartSkipFlow<V>(
    private val now: () -> Long,
    private val confirmDelayMs: Long = CONFIRM_DELAY_MS,
    private val heartbeatMs: Long = HEARTBEAT_MS,
) {
    enum class Purpose { R1, R2, WATCH }

    sealed interface Step<out V> {
        data class Read(val purpose: Purpose) : Step<Nothing>

        /** Record (or prompt). [confirmTookMs] and [trigger] only after a skip candidate was confirmed against. */
        data class Proceed<V>(val read: V, val confirmTookMs: Long?, val trigger: String?) : Step<V>

        data class Skip<V>(val pkg: String, val read: V, val confirmTookMs: Long, val trigger: String) : Step<V>

        /** A skip turned out wrong during the call: record from now. */
        data class Reverse<V>(val read: V) : Step<V>

        data class ScheduleTimer(val ms: Long) : Step<Nothing>
        object CancelTimer : Step<Nothing>
        data class ScheduleHeartbeat(val ms: Long) : Step<Nothing>
        object CancelHeartbeat : Step<Nothing>
    }

    enum class Phase { IDLE, READING_R1, CONFIRMING, READING_R2, WATCHING, READING_WATCH, DONE }

    var phase: Phase = Phase.IDLE
        private set

    /** The excluded package R1 found, while confirming or watching. */
    private var candidate: String? = null

    /** When R1 returned a skip candidate (for the `confirm took` line). */
    private var candidateAt = 0L

    /** What made R2 run: "change" or "timer". */
    private var trigger = "timer"

    /** An audio change arrived while a read was in flight: exactly one more read when it returns (M4). */
    private var changePending = false

    /** The watch read in flight came from the heartbeat, which re-arms itself after it. */
    private var readFromHeartbeat = false

    fun begin(): List<Step<V>> {
        if (phase != Phase.IDLE) return emptyList()
        phase = Phase.READING_R1
        return listOf(Step.Read(Purpose.R1))
    }

    /** [skipPkg]: the excluded package this read would skip, or null. */
    fun onRead(read: V, skipPkg: String?): List<Step<V>> = when (phase) {
        Phase.READING_R1 -> afterR1(read, skipPkg)
        Phase.READING_R2 -> afterR2(read, skipPkg)
        Phase.READING_WATCH -> afterWatch(read, skipPkg)
        else -> emptyList()
    }

    private fun afterR1(read: V, skipPkg: String?): List<Step<V>> {
        if (skipPkg == null) {
            phase = Phase.DONE
            return listOf(Step.Proceed(read, null, null))
        }
        candidate = skipPkg
        candidateAt = now()
        if (changePending) {
            // A change came while R1 was being read (R3-1): confirm against it now, not in a second.
            changePending = false
            trigger = "change"
            phase = Phase.READING_R2
            return listOf(Step.Read(Purpose.R2))
        }
        phase = Phase.CONFIRMING
        return listOf(Step.ScheduleTimer(confirmDelayMs))
    }

    private fun afterR2(read: V, skipPkg: String?): List<Step<V>> {
        val took = now() - candidateAt
        if (skipPkg != null && skipPkg == candidate) {
            phase = Phase.WATCHING
            changePending = false
            return listOf(Step.Skip(skipPkg, read, took, trigger), Step.ScheduleHeartbeat(heartbeatMs))
        }
        phase = Phase.DONE
        return listOf(Step.Proceed(read, took, trigger))
    }

    private fun afterWatch(read: V, skipPkg: String?): List<Step<V>> {
        if (skipPkg == null || skipPkg != candidate) {
            phase = Phase.DONE
            changePending = false
            return listOf(Step.CancelHeartbeat, Step.Reverse(read))
        }
        val rearm = readFromHeartbeat
        readFromHeartbeat = false
        if (changePending) {
            changePending = false
            phase = Phase.READING_WATCH
            return listOfNotNull<Step<V>>(if (rearm) Step.ScheduleHeartbeat(heartbeatMs) else null, Step.Read(Purpose.WATCH))
        }
        phase = Phase.WATCHING
        return if (rearm) listOf(Step.ScheduleHeartbeat(heartbeatMs)) else emptyList()
    }

    fun onAudioChange(): List<Step<V>> = when (phase) {
        Phase.READING_R1, Phase.READING_R2, Phase.READING_WATCH -> { changePending = true; emptyList() }
        Phase.CONFIRMING -> {
            trigger = "change"
            phase = Phase.READING_R2
            listOf(Step.CancelTimer, Step.Read(Purpose.R2))
        }
        Phase.WATCHING -> {
            phase = Phase.READING_WATCH
            listOf(Step.Read(Purpose.WATCH))
        }
        Phase.IDLE, Phase.DONE -> emptyList()
    }

    fun onTimer(): List<Step<V>> {
        if (phase != Phase.CONFIRMING) return emptyList()
        trigger = "timer"
        phase = Phase.READING_R2
        return listOf(Step.Read(Purpose.R2))
    }

    fun onHeartbeat(): List<Step<V>> = when (phase) {
        Phase.WATCHING -> {
            phase = Phase.READING_WATCH
            readFromHeartbeat = true
            listOf(Step.Read(Purpose.WATCH))
        }
        // A read is already in flight: it counts as the heartbeat's read, which then re-arms.
        Phase.READING_WATCH -> { readFromHeartbeat = true; emptyList() }
        else -> emptyList()
    }

    companion object {
        const val CONFIRM_DELAY_MS = 1_000L
        const val HEARTBEAT_MS = 30_000L
    }
}
