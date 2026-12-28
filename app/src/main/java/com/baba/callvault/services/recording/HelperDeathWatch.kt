/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import android.os.IBinder
import com.baba.callvault.services.recording.verdict.HelperDeath
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines
import com.baba.callvault.utils.safelog.templates.CallLines
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * BabApps #685, logging only: did the recorder helper die during this carrier call, and did resilient recording (the handoff)
 * keep the call? The direct path tells it what it already learns (the liveness poll, the release-time identity check); the
 * handoff path has one death link on the recorder binder, which costs nothing per buffer. It never stops, restarts or changes
 * a capture. One per engine, so one per call.
 */
class HelperDeathWatch(private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    @Volatile private var armedAtMs = NOT_SET
    @Volatile private var onHandoff = false
    private val diedAt = AtomicLong(NOT_SET)
    private val finished = AtomicBoolean(false)
    @Volatile private var handoffLink: VoipDaemonContinuity.StartBinderWatch? = null

    /** The direct (recorder-owned) capture began. The first arm of a call wins. */
    fun armDirect() { arm(handoff = false) }

    /** The handoff established: the app now owns the capture. Watches [binder], the recorder helper it came from. */
    fun armHandoff(binder: IBinder?) {
        if (!arm(handoff = true)) return
        if (binder == null) {
            AppLogger.w(TAG, "No recorder binder for this handoff call: a recorder helper death during it will not be noticed")
            return
        }
        val link = VoipDaemonContinuity.StartBinderWatch(binder, startedAtMs = armedAtMs, now = now)
        handoffLink = link
        if (link.linked) return
        // An already-dead binder cannot be linked: the helper died between delivering the handoff and now, which is a death during this call.
        AppLogger.w(TAG, "Could not watch the recorder helper for this handoff call (${link.linkFailure})")
        if (!runCatching { binder.isBinderAlive }.getOrDefault(true)) noteDeath()
    }

    /** The helper was found dead (or replaced by a relaunched one). The first moment noted wins. */
    fun noteDeath() {
        if (armedAtMs != NOT_SET) diedAt.compareAndSet(NOT_SET, now())
    }

    /** The handoff capture is over (it ended early): a helper death after this cut nothing and saved nothing. */
    fun captureEnded() = takeLink()

    /** Null while not watched; NONE when the helper lived. */
    val death: HelperDeath? get() = when {
        armedAtMs == NOT_SET -> null
        diedAt.get() == NOT_SET -> HelperDeath.NONE
        onHandoff -> HelperDeath.HANDOFF_CONTINUED
        else -> HelperDeath.DIRECT_CUT
    }

    /** When the helper died, in ms after the capture began; -1 when it did not. */
    val diedAtMs: Long get() = diedAt.get().takeIf { it != NOT_SET }?.let { (it - armedAtMs).coerceAtLeast(0L) } ?: -1L

    /**
     * At release: [diedNow] is the release's own finding that the helper is gone. Returns the one always-on line for a death
     * during the call, at most once per call; null when the helper lived or the call was not watched.
     */
    fun finish(path: CallEndLines, diedNow: Boolean = false): SafeLine? {
        takeLink()
        if (diedNow) noteDeath()
        if (!finished.compareAndSet(false, true)) return null
        return line(death, diedAtMs, path)
    }

    @Synchronized private fun arm(handoff: Boolean): Boolean {
        if (armedAtMs != NOT_SET) return false
        onHandoff = handoff // before the time: a reader that sees the call armed sees its path too
        armedAtMs = now()
        return true
    }

    private fun takeLink() {
        val link = handoffLink ?: return
        handoffLink = null
        link.diedAtMs()?.let { diedAt.compareAndSet(NOT_SET, it) }
        link.close()
    }

    companion object {
        private const val TAG = "CV:HelperDeathWatch"
        private const val NOT_SET = Long.MIN_VALUE

        fun line(death: HelperDeath?, diedAtMs: Long, path: CallEndLines): SafeLine? = when (death) {
            HelperDeath.HANDOFF_CONTINUED -> SafeLine.of(CallLines.ENG_HELPER_DIED_HANDOFF, Arg.ms(diedAtMs), CallWords.word(path))
            HelperDeath.DIRECT_CUT -> SafeLine.of(CallLines.ENG_HELPER_DIED_CUT, Arg.ms(diedAtMs), CallWords.word(path))
            HelperDeath.NONE, null -> null
        }
    }
}
