/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.RecorderServerLauncher
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import java.util.concurrent.atomic.AtomicBoolean

/**
 * W3-G06 §2.9: what a FAST call bring-up skipped (the launcher's USB-default refresh and the WD release), done after the start.
 *
 * Runs on the phone-call service's own scope (its IO dispatcher, cancelled in its onDestroy), never on a thread of its own
 * (G06-B2 r2, Kotlin M1). It belongs to ONE call: [run] gets that call's `ended` (its STOP, a newer START, STOPPED) and skips with a
 * line once it fires: before the lock, as the lock wait's stop, and right before the WD release (Kotlin M2). Coalesced: a request
 * while one is claimed is folded into it. Every outcome is an always-on line (general M4). No switch of its own is written (Q13):
 * the release is the launcher's, under its normal ownership rule.
 */
object PostStartWork {

    const val LOCK_WAIT_MS = 10_000L

    private val pending = AtomicBoolean(false)

    /** True when the caller should run the work; false when one is already claimed (this request is folded into it). */
    fun claim(context: Context): Boolean {
        if (pending.compareAndSet(false, true)) return true
        line(context, "post-start work already queued for an earlier start; folded into it")
        return false
    }

    /** Frees the claim; safe to call twice (the runner's finally and the scope job's completion). */
    fun release() {
        pending.set(false)
    }

    /** The work, on the caller's (IO) thread. [ended] is the call's own end. */
    fun run(context: Context, ended: () -> Boolean, clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
        try {
            if (ended()) {
                line(context, "post-start work skipped: the call ended before it ran")
                return
            }
            val deadline = clock() + LOCK_WAIT_MS
            AdbShell.heavyAdbLock.withLockWaiting(
                "post-start work",
                stop = { ended() || clock() >= deadline },
                onBusy = { holder ->
                    line(
                        context,
                        if (ended()) "post-start work skipped: the call ended while it waited for the heavy ADB lock"
                        else "post-start work skipped: the heavy ADB lock stayed busy (${holder ?: "unknown holder"}); the next bring-up does it",
                    )
                },
            ) {
                AdbShell.asAdbUser(context, "post-start work") {
                    val released = RecorderServerLauncher.applyWdPolicyAfterStart(context, stillLive = { !ended() })
                    line(context, if (released) "post-start work ran: USB refresh and WD release" else "post-start work ran the USB refresh; the WD release was skipped (the call ended)")
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            line(context, "post-start work interrupted")
        } catch (e: Exception) {
            line(context, "post-start work failed: ${com.baba.callvault.system.diagnostics.CallEndLog.describe(e)}")
        } finally {
            release()
        }
    }

    @LegacyAlwaysOnLine
    private fun line(context: Context, text: String) {
        runCatching { TransportTimeline.event(context, text) }
    }
}
