/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder

/**
 * Which audioserver life the judge's answers come from (BabApps #579, design D21): audio player and session ids restart when audioserver
 * restarts, so the app must not reuse what it learnt about them across a restart. At the first judge read the recorder links to
 * `media.audio_flinger` ([lookup]); each death steps [deaths] and links to the new audioserver, polling every [RELINK_EVERY_MS] up to
 * [RELINK_TRIES] times, then again at the next read. One per host; [nonce] tells hosts apart.
 *
 * Every answer ends with `;aepoch=<nonce hex>:<deaths>`, or `:unlinked` while no audioserver is linked (the app then reuses nothing).
 * Stamped at the END of the read (coordinator addendum r7a L3): an answer read across a restart carries the new epoch.
 */
internal class AudioServerEpoch(
    private val lookup: () -> IBinder? = { audioFlinger() },
    private val nonce: Long = java.security.SecureRandom().nextLong(),
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val start: (Runnable) -> Unit = { Thread(it, "cv-aepoch-relink").apply { isDaemon = true }.start() },
) {
    private val lock = Any()
    private var linked: IBinder? = null
    private var deaths = 0L
    private var relinking = false
    private val recipient = IBinder.DeathRecipient { died() }

    /** A crossed epoch has no usable payload. Keep the end stamp so the app can invalidate old answers. */
    fun owners(read: () -> String?): String? {
        val before = field()
        val text = read() ?: return null
        val end = field()
        return if (before == end) text + end else end
    }

    fun field(): String {
        val needLink = synchronized(lock) { linked == null && !relinking }
        if (needLink) tryLink()
        val word = synchronized(lock) { if (linked != null) deaths.toString() else UNLINKED }
        return ";aepoch=${java.lang.Long.toHexString(nonce)}:$word"
    }

    /** Never holds [lock] across the lookup or the link. */
    private fun tryLink(): Boolean {
        val binder = runCatching { lookup() }.getOrNull() ?: return false
        if (runCatching { binder.linkToDeath(recipient, 0) }.isFailure) return false
        synchronized(lock) { linked = binder }
        return true
    }

    private fun died() {
        synchronized(lock) {
            deaths++
            linked = null
            if (relinking) return
            relinking = true
        }
        start(Runnable {
            try {
                for (i in 1..RELINK_TRIES) {
                    sleep(RELINK_EVERY_MS)
                    if (tryLink()) break
                }
            } finally {
                synchronized(lock) { relinking = false }
            }
        })
    }

    companion object {
        const val RELINK_EVERY_MS = 1_000L
        const val RELINK_TRIES = 30
        const val UNLINKED = "unlinked"
        private const val AUDIO_FLINGER = "media.audio_flinger"

        /** `ServiceManager.checkService`: never waits for the service (getService would block up to seconds while audioserver restarts). */
        private fun audioFlinger(): IBinder? = VoipCallCandidatesReads.serviceBinder(AUDIO_FLINGER, method = "checkService")
    }
}
