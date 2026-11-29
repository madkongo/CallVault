/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import android.content.Context
import com.baba.callvault.ProcessScope
import com.baba.callvault.integrations.adb.LoopbackArm
import com.baba.callvault.integrations.adb.OfflineRecording
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.ui.common.OfflineDialogMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * The off-Wi-Fi toggle's transition, held by the process (G11-A, N2-084). The arming ran in the dialog's
 * `rememberCoroutineScope()`: a rotation dropped its result, the failure reason was never shown, and the toggle (having
 * re-read the opt-in that `enableWithOptIn` sets before arming) stayed ON after a failed arm.
 *
 * [start] runs [OfflineRecording.enable] or [OfflineRecording.disable] **unchanged** (G04 owns them) on the process scope,
 * one at a time, and publishes [Transition.Done] with the result. A Done the user has not seen is shown again after a
 * recreation or when Settings opens again, until [markSeen]. The runner adds no write of its own: after a process death
 * mid-arm the toggle shows what the preferences hold.
 */
object OfflineToggleRunner {

    sealed interface Transition {
        object Idle : Transition
        data class Working(val mode: OfflineDialogMode) : Transition
        /** [armed]: the enable's result (null for a disable); [closed]: the disable's result (null for an enable). */
        data class Done(val mode: OfflineDialogMode, val armed: LoopbackArm?, val closed: Boolean?, val seq: Long, val seen: Boolean) : Transition
    }

    private val _state = MutableStateFlow<Transition>(Transition.Idle)
    val state: StateFlow<Transition> = _state.asStateFlow()
    private val seqs = AtomicLong(0)

    /** The ADB work. Seams for tests; always [OfflineRecording] in the app. */
    @androidx.annotation.VisibleForTesting
    internal var enable: (Context) -> LoopbackArm = { OfflineRecording.enable(it) }

    @androidx.annotation.VisibleForTesting
    internal var disable: (Context) -> Boolean = { OfflineRecording.disable(it) }

    /** Starts [mode] unless a transition is already running (single flight). Returns whether it started. */
    @Synchronized
    fun start(context: Context, mode: OfflineDialogMode): Boolean {
        if (_state.value is Transition.Working) return false
        val app = context.applicationContext
        _state.value = Transition.Working(mode)
        ProcessScope.scope.launch {
            // A hard bound (r3): the blocking call runs on its own lane and the wait for it is cancellable, so the toggle leaves
            // Working by the deadline even when the call ignores interrupts (an ADB socket, OfflineRecording's own lock). The
            // late result is logged and dropped; the lane stays busy, so a later start queues behind it and never overlaps it.
            val seq = seqs.incrementAndGet()
            val work = ProcessScope.scope.async(adbLane) {
                when (mode) {
                    OfflineDialogMode.ENABLE -> Transition.Done(mode, enable(app), null, seq, seen = false)
                    // A listener closed at once needs no result dialog: it closes on its own, as before.
                    OfflineDialogMode.DISABLE -> disable(app).let { closed -> Transition.Done(mode, null, closed, seq, seen = closed) }
                }
            }
            val done = com.baba.callvault.utils.runCatchingSuspend {
                kotlinx.coroutines.withTimeoutOrNull(boundMs) { work.await() } ?: run {
                    CallEndLog.record(app, SafeLine.of(UiLines.TOGGLE_TIMED_OUT))
                    work.invokeOnCompletion { cause -> lateFinish(app, work, cause) }
                    unknown(mode, seq)
                }
            }.getOrElse {
                // OfflineRecording reports its outcomes as values; a throw is UNKNOWN, never a specific reason (review L4).
                CallEndLog.record(app, SafeLine.of(UiLines.TOGGLE_THREW, Arg.cls(it)))
                unknown(mode, seq)
            }
            _state.value = done
        }
        return true
    }

    /** Logs what a timed-out transition finally did (r4): an enable that armed late is on record, though not shown. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun lateFinish(app: Context, work: kotlinx.coroutines.Deferred<Transition.Done>, cause: Throwable?) {
        val outcome: SafeLine = if (cause != null) SafeLine.of(UiLines.TOGGLE_LATE_THREW, Arg.cls(cause))
        else runCatching { work.getCompleted() }.getOrNull()?.let { SafeLine.of(UiLines.TOGGLE_LATE_RESULT, it.armed?.let { arm -> Arg.code(arm) } ?: nullWord(), it.closed?.let { c -> Arg.flag(c) } ?: nullWord()) }
            ?: SafeLine.of(UiLines.TOGGLE_LATE_UNREAD)
        CallEndLog.record(app, SafeLine.of(UiLines.TOGGLE_LATE, Arg.line(outcome)))
    }

    private fun nullWord(): Arg = Arg.line(SafeLine.of(UiLines.WORD_NULL))

    /** A result nobody observed: no arm reason and no close answer, shown as "couldn't confirm". */
    private fun unknown(mode: OfflineDialogMode, seq: Long) = Transition.Done(mode, null, null, seq, seen = false)

    /** The ADB work's own lane: one transition at a time, a parallelism-1 view of Dispatchers.IO (no new thread). */
    private val adbLane = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1)

    /** The bound on one enable or disable: about three times the slowest arming seen (a Wireless-debugging restart). */
    @androidx.annotation.VisibleForTesting
    internal var boundMs: Long = 90_000L

    /** The user saw the result of [seq] (OK, or the success auto-close). */
    @Synchronized
    fun markSeen(seq: Long) {
        val current = _state.value
        if (current is Transition.Done && current.seq == seq) _state.value = current.copy(seen = true)
    }

    /** What the toggle shows: `checked` and `enabled` (tappable) for [transition], with the stored opt-in [stored]. */
    data class ToggleLook(val checked: Boolean, val enabled: Boolean)

    fun toggleLook(transition: Transition, stored: Boolean, supported: Boolean): ToggleLook = when (transition) {
        is Transition.Working -> ToggleLook(checked = transition.mode == OfflineDialogMode.ENABLE && supported, enabled = false)
        else -> ToggleLook(checked = stored && supported, enabled = supported)
    }

    /** What the dialog shows, or null for no dialog. [asking] is the local, saveable "the user tapped the toggle" step. */
    sealed interface DialogView {
        object Warning : DialogView
        data class Working(val mode: OfflineDialogMode) : DialogView
        data class Succeeded(val seq: Long) : DialogView
        data class Failed(val reason: LoopbackArm, val seq: Long) : DialogView
        /** The transition threw or did not return in time: what happened is unknown. */
        data class Unknown(val seq: Long) : DialogView
        data class LeftOpen(val seq: Long) : DialogView
    }

    fun dialogView(transition: Transition, asking: OfflineDialogMode?): DialogView? {
        if (transition is Transition.Working) return DialogView.Working(transition.mode)
        if (transition is Transition.Done && !transition.seen) return when {
            transition.armed == null && transition.closed == null -> DialogView.Unknown(transition.seq)
            transition.mode == OfflineDialogMode.ENABLE && transition.armed == LoopbackArm.ARMED -> DialogView.Succeeded(transition.seq)
            transition.mode == OfflineDialogMode.ENABLE -> transition.armed?.let { DialogView.Failed(it, transition.seq) } ?: DialogView.Unknown(transition.seq)
            else -> DialogView.LeftOpen(transition.seq)
        }
        return if (asking == OfflineDialogMode.ENABLE) DialogView.Warning else null
    }
}
