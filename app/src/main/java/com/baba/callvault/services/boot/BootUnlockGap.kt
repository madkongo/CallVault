/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.data.health.CallLogReader
import com.baba.callvault.data.health.GapExpectation
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/**
 * BabApps N2-019 (design W1-G04 §6b): at BOOT_COMPLETED (after the first unlock) say how many calls started between the restart and the
 * unlock without a recording, because Android does not let CallVault start before the phone is unlocked. Only a count, and only from
 * positive evidence: the call log read, the boot's wall time unmoved since the locked-boot step noted it, setup done and recording on.
 * Anything unreadable gives no claim, said in the always-on log.
 */
object BootUnlockGap {
    /** A boot clock that differs from the one noted at the locked boot by more than this was moved by a clock change: nothing is counted. */
    const val CLOCK_TOLERANCE_MS = 10_000L

    /** Answered calls shorter than this are ignored, as in the Home sweep. */
    const val MIN_ANSWERED_SECONDS = 5L

    enum class Skip { FAILED, NOT_SET_UP, RECORDING_OFF, LOCKED_STEP_NOT_NOTED, CLOCK_MOVED, NO_CALL_LOG_PERMISSION, NO_CALL_LOG }

    /** The calls the notice counts: answered, started between [bootWallMs] and [unlockWallMs], of a direction CallVault records, and not seen by the recorder. */
    fun missed(
        entries: List<CallLogEntry>,
        observedCallEnds: List<Long>,
        bootWallMs: Long,
        unlockWallMs: Long,
        autoRecordIncoming: Boolean,
        autoRecordOutgoing: Boolean,
    ): List<CallLogEntry> = entries
        .filter { it.startedAt in bootWallMs..unlockWallMs }
        .filter { it.durationSeconds >= MIN_ANSWERED_SECONDS }
        .filter { if (it.isIncoming) autoRecordIncoming else autoRecordOutgoing }
        .filterNot { entry ->
            val end = entry.startedAt + entry.durationSeconds * 1_000L
            observedCallEnds.any { kotlin.math.abs(it - end) <= GapExpectation.TOLERANCE_MS }
        }

    /** Whether the boot's wall time is still the one the locked-boot step noted (no clock change in between). 0 means the step noted nothing. */
    fun clockUnmoved(lockedBootWallMs: Long, bootWallMs: Long): Boolean =
        lockedBootWallMs > 0L && kotlin.math.abs(lockedBootWallMs - bootWallMs) <= CLOCK_TOLERANCE_MS

    /** Off the main thread (a call-log query and preference reads). Never throws; every outcome is one always-on line. */
    fun run(context: Context, nowWallMs: Long = System.currentTimeMillis(), nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        runCatching { runChecked(context, nowWallMs, nowElapsedMs) }
            .onFailure { say(context.applicationContext, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.FAILED))) }
    }

    private fun runChecked(context: Context, nowWallMs: Long, nowElapsedMs: Long) {
        val app = context.applicationContext
        val prefs = AppPreferences(app)
        val bootWall = nowWallMs - nowElapsedMs
        val lockedWall = LockedBootMirror.lockedBootWall(app)
        sayLockedBootOutcome(app, lockedWall, bootWall)
        val skip: Skip? = when {
            !prefs.isPrivilegedTransportSetUp() -> Skip.NOT_SET_UP
            prefs.getRecordingState() == RecordingState.STOPPED -> Skip.RECORDING_OFF
            lockedWall <= 0L -> Skip.LOCKED_STEP_NOT_NOTED
            !clockUnmoved(lockedWall, bootWall) -> Skip.CLOCK_MOVED
            !PermissionChecks.hasCallLogPermission(app) -> Skip.NO_CALL_LOG_PERMISSION
            else -> null
        }
        if (skip != null) return say(app, SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(skip)))
        val entries = CallLogReader.entriesSinceOrNull(app, bootWall - 1) ?: return say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.NO_CALL_LOG)))
        val store = SetupHealthStore(app)
        val calls = missed(
            entries, store.read().observedCallEnds, bootWall, nowWallMs,
            prefs.isAutoRecordIncomingEnabled(), prefs.isAutoRecordOutgoingEnabled(),
        )
        if (calls.isEmpty()) return say(app, SafeLine.of(WdLines.BG_NONE_MISSED))
        // Marked first, so Home's own sweep does not raise the same calls again; a failed notice leaves the marks (the count was still told in the log).
        calls.forEach { runCatching { store.observeCall(it.startedAt + it.durationSeconds * 1_000L) } }
        val shown = runCatching { SilentFailureNotifier.noteCallsMissedBeforeUnlock(app, calls.size) }.getOrDefault(false)
        say(app, SafeLine.of(WdLines.BG_COUNTED, Arg.count(calls.size)))
        if (!shown) say(app, SafeLine.of(WdLines.BG_COUNT_UNKNOWN, Arg.code(Skip.NO_CALL_LOG)))
    }

    /**
     * What the locked-boot step left behind, said once after the unlock: posted, or why not (a failure class, the flag off, notifications off, the
     * step never ran). An outcome of an earlier boot (a clock that moved, or none noted) is not claimed: it reads [LockedBootMirror.Outcome.NOT_RUN].
     * Always read, so the file is reset for the next boot.
     */
    internal fun sayLockedBootOutcome(context: Context, lockedWallMs: Long, bootWallMs: Long) {
        val noted = LockedBootMirror.takeOutcome(context)
        val outcome = if (clockUnmoved(lockedWallMs, bootWallMs)) noted else LockedBootMirror.Outcome.NOT_RUN
        say(
            context,
            if (outcome == LockedBootMirror.Outcome.POSTED) SafeLine.of(WdLines.BG_NOTICE_POSTED)
            else SafeLine.of(WdLines.BG_NOTICE_NOT_POSTED, Arg.code(outcome)),
        )
    }

    private fun say(context: Context, line: SafeLine) {
        runCatching { UsbDebuggingEvents.record(context, line) }
    }
}
