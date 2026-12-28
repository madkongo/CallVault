/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One detector episode. Only the existing start worker reads Android or enters the coordinator. */
internal class VoipMicStart(
    private val post: (Runnable) -> Boolean,
    private val endSeen: VoipDaemonContinuity.EndSeenStamp,
    private val markerDir: () -> java.io.File,
    private val log: (SafeLine) -> Unit,
) {
    private class Pending(
        val app: CallAppIdentity.App,
        val request: StartRequest,
        val read: () -> CallAppIdentity.Verdict,
        val resume: (StartRequest) -> Unit,
    )

    private val pending = AtomicReference<Pending?>()
    private val queued = AtomicBoolean()
    @Volatile private var ended = false

    /** True consumes the request. False leaves the normal start (including #522) untouched. */
    fun start(request: StartRequest, read: () -> CallAppIdentity.Verdict, resume: (StartRequest) -> Unit): Boolean {
        if (ended || !request.isLive()) return true
        if (pending.get() != null) return true
        val app = request.verdict.silencedApp ?: return false
        val pkg = app.pkg ?: return false
        val wait = Pending(app, request, read, resume)
        if (pending.compareAndSet(null, wait)) {
            log(VoipMicQuirk.engage(markerDir, pkg))
            // Cover an audio change during the original identity read, before the watch was armed.
            if (ended) end() else onChange()
        }
        return true
    }

    /** Recording/playback callbacks and the existing probe heartbeat. No extra timer or capture. */
    fun onChange() {
        val wait = pending.get() ?: return
        if (ended || !queued.compareAndSet(false, true)) return
        if (!post(Runnable {
                queued.set(false)
                if (!ended && pending.get() === wait && wait.request.isLive()) checkInput(wait)
            })) queued.set(false)
    }

    private fun checkInput(wait: Pending) {
        val fresh = runCatching { wait.read() }.getOrElse {
            AppLogger.w("CV:VoipStart", "Call microphone read failed: ${it.javaClass.simpleName}")
            return
        }
        if (wait.app !in fresh.clearApps || (!wait.request.manual && fresh.isSkipCandidate)) return
        // The detector marks a possible hang-up before its debounce. A route dip can clear it.
        if (endSeen.value() != null || ended || !wait.request.isLive() || !pending.compareAndSet(wait, null)) return
        // Retain the original identity and exclusions even when VC was replaced with a plain MIC.
        if (!ended) wait.resume(wait.request.copy(
            isLive = { !ended && wait.request.isLive() },
            deferForDip = { deferForDip(wait) },
        ))
    }

    /** A dip during output preparation can still clear. Only a new input read may resume us. */
    private fun deferForDip(wait: Pending): Boolean {
        if (ended || !wait.request.isLive()) return true
        if (endSeen.value() == null) return false
        if (pending.compareAndSet(null, wait) && ended) end()
        return true
    }

    fun end() {
        ended = true
        if (pending.getAndSet(null) != null) log(SafeLine.of(VoipLines.MIC_WAIT_ENDED))
    }
}
