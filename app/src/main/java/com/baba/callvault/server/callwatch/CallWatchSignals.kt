/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.StoppedReturnPolicy

/**
 * What the recorder's existing app watch (AppStartBinderSender) tells the call watch (design §5.4 step 4 and step 6, r4 M1): the app's
 * provider binder died, a sign of the app came (stamped before the echo filter), and whether the uid observer is registered. A no-op
 * until a host is armed, so an unarmed recorder adds no work.
 */
object CallWatchSignals {
    interface Listener {
        fun onAppDied()
        fun onDeathVerdict(verdict: StoppedReturnPolicy.Verdict?)
        fun onAppSign()
        fun onUidObserver(ok: Boolean)
        fun ownsCapture(): Boolean = false
    }

    /** §5.5 (r2 M8): the app died while a watch session records: the watch ends it; no orphan watch loop, no cut-off wording. */
    fun watchOwnsCapture(): Boolean = listener?.ownsCapture() == true

    @Volatile var listener: Listener? = null
    @Volatile var uidObserverOk: Boolean = false
        private set

    fun uidObserver(ok: Boolean) { uidObserverOk = ok; listener?.onUidObserver(ok) }
    fun appSign() { listener?.onAppSign() }

    /**
     * The death verdict for the cache is read only when a host is armed: stopped-at-death about 2 s after the death and, only if stopped,
     * the exit record (§5.4 step 4). [readStopped] and [readExit] run on the caller's death thread, never on a call path.
     */
    internal fun appDied(readStopped: () -> Boolean?, readExit: () -> com.baba.callvault.server.ExitInfoRead.Result, sleep: (Long) -> Unit = Thread::sleep) {
        val s = listener ?: return
        s.onAppDied()
        Thread({
            runCatching {
                sleep(STOPPED_READ_DELAY_MS)
                val stopped = readStopped()
                val exit = if (stopped == true) readExit() else null
                val v = StoppedReturnPolicy.verdict(
                    StoppedReturnPolicy.Input(stopped, stopped, exit?.cause, exit?.readable ?: false, exit?.newerUser ?: false, 0),
                )
                s.onDeathVerdict(v)
            }.onFailure { s.onDeathVerdict(StoppedReturnPolicy.Verdict.STOPPED_UNKNOWN) }
        }, "cv-callwatch-death").start()
    }

    const val STOPPED_READ_DELAY_MS = 2_000L
}
