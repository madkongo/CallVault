/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * How the Shizuku host learns the app's provider binder WITHOUT a `call` (W3-G05 §4.1, #397).
 *
 * The standalone host gets that binder as a side effect of delivering its own binder to the app. The Shizuku host never delivers (the
 * app binds it through Shizuku), so it reaches the provider through the activity manager and only links to its death: the app sees
 * nothing, and the app-death watch ([AppStartBinderSender]) then finalises or hands over a recording the app left behind.
 *
 * A touch starts the app's process when the package is not stopped, so it runs only when the package is POSITIVELY not stopped
 * ([isAppStopped] == false). Stopped or unreadable: no touch, one line. It is asked for at registration and once more per app death,
 * on the first client call (the restarted app's provider is a new binder), at most [MAX_TOUCHES_PER_DEATH] times and never twice at
 * once, so a failing touch cannot become a binder call per client transaction.
 *
 * Every call happens on [post]'s thread (the sender's worker), never on a binder thread of the host.
 */
internal class OwnerWatchTouch(
    private val isAppStopped: () -> Boolean?,
    private val touch: () -> Boolean,
    private val post: (() -> Unit) -> Unit,
    private val say: (String) -> Unit,
) {
    private val inFlight = AtomicBoolean(false)
    private val touches = AtomicInteger(0)

    /** Asks for a touch unless one is running or this death's budget is spent. Returns whether one was posted. */
    fun request(): Boolean {
        if (touches.get() >= MAX_TOUCHES_PER_DEATH) return false
        if (!inFlight.compareAndSet(false, true)) return false
        touches.incrementAndGet()
        post {
            try {
                run()
            } finally {
                inFlight.set(false)
            }
        }
        return true
    }

    /** The app's provider died: the next watch gets a fresh budget. */
    fun onAppDied() = touches.set(0)

    private fun run() {
        val stopped = try { isAppStopped() } catch (t: Throwable) { null }
        if (stopped != false) {
            say("owner watch: the app is stopped or its state is unreadable; not touching it")
            return
        }
        val reached = try { touch() } catch (t: Throwable) { say("owner watch: touching the app's provider threw ${t.javaClass.simpleName}"); return }
        if (!reached) say("owner watch: the app's provider could not be reached")
    }

    companion object {
        const val MAX_TOUCHES_PER_DEATH = 3
    }
}
