/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import android.os.IBinder

/**
 * W3-G06 §2.3 (#252, H2, H6): a call path's bring-up. Replaces the call paths' `RecorderBackend.ensureRunning`.
 *
 * | Row | Check | Action |
 * |---|---|---|
 * | 1 | the call's stop fired | CANCELLED (the path's own cancel branch follows) |
 * | 2 | not all of row 3 | today's path ([RecorderBackend.ensureRunning]); a held binder that is dead is dropped first |
 * | 3 | standalone mode, a held binder, alive, the host a finished clear ran on ([StaleClearMemo]), no run in flight | FAST: no lock, no probe, no join; [com.baba.callvault.services.recording.PostStartWork] after the start |
 *
 * One host (H6): a new host appears only through a run, every run checks the held binder before it launches, row 3 needs no run in
 * flight, and the memo is set only by a finished clear on that very binder. Shizuku mode and non-call callers keep today's path.
 */
object CallBringUp {

    enum class Outcome { CANCELLED, FAST, BROUGHT_UP, NOT_UP }

    /** The facts row 3 reads, for the tests and the line. */
    data class Facts(val standalone: Boolean, val held: IBinder?, val alive: Boolean, val cleared: Boolean, val runInFlight: Boolean)

    /** Row 3 holds. */
    fun mayGoFast(f: Facts): Boolean = f.standalone && f.held != null && f.alive && f.cleared && !f.runInFlight

    /**
     * One call bring-up's verdict: the [outcome], the [host] binder it verified (for the path's re-verify right before its start,
     * §2.4), and whether a dead held binder was dropped first.
     */
    data class Result(val outcome: Outcome, val host: IBinder?, val droppedDead: Boolean)

    /** Whether this thread's last [ensure] went FAST, so the post-start work is due after its start (§2.9). */
    private val lastFast = ThreadLocal<Boolean>()

    fun ensure(context: Context, stop: () -> Boolean = BringUpDeadline.current()): Result {
        lastFast.set(false)
        if (stop()) return Result(Outcome.CANCELLED, null, droppedDead = false)
        val held = RecorderConnection.service?.asBinder()
        val alive = held != null && runCatching { held.isBinderAlive }.getOrDefault(false)
        val facts = Facts(
            standalone = RecorderBackend.isStandaloneMode(context),
            held = held,
            alive = alive,
            cleared = StaleClearMemo.isClearedHost(held),
            runInFlight = RecorderBackend.standaloneRunInFlight,
        )
        if (mayGoFast(facts)) {
            lastFast.set(true)
            return Result(Outcome.FAST, held, droppedDead = false)
        }
        // Row 2: a present but dead binder is dropped, so the launcher's "a binder is held" cannot call it live.
        val dropped = held != null && !alive && runCatching { !held.isBinderAlive }.getOrDefault(false)
        if (dropped) RecorderConnection.forceClear("call bring-up: the held recorder binder is dead")
        val up = RecorderBackend.ensureRunning(context)
        return Result(if (up) Outcome.BROUGHT_UP else Outcome.NOT_UP, RecorderConnection.service?.asBinder(), dropped)
    }

    /** True when the recorder is up (FAST or brought up). */
    fun isUp(o: Outcome): Boolean = o == Outcome.FAST || o == Outcome.BROUGHT_UP

    /** Reads and clears this thread's FAST mark: true when the deferred USB refresh and WD release are due after the start (§2.9). */
    fun consumeFast(): Boolean = (lastFast.get() == true).also { lastFast.set(false) }
}
