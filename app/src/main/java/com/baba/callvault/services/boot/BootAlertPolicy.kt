/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.integrations.adb.WifiState

/** Why the recorder was not up when the boot bring-up gave up (audit #13, review C48c). */
enum class BootDownReason {
    /** No Wi-Fi association yet: Wireless debugging cannot run, and after a reboot Wi-Fi is often still joining. */
    NO_WIFI,

    /** Anything else; never given a grace period. */
    OTHER;

    companion object {
        /** Shizuku mode needs no Wi-Fi to bring the recorder up, so "no Wi-Fi" is never its reason and nothing is deferred for it. */
        fun of(wifi: WifiState, shizukuMode: Boolean = false): BootDownReason =
            if (!shizukuMode && wifi == WifiState.NOT_CONNECTED) NO_WIFI else OTHER
    }
}

/**
 * When the boot path may say "CallVault cannot record right now". Wi-Fi is usually still associating in the first
 * minute or two after BOOT_COMPLETED, and the Wi-Fi join relaunches the recorder by itself (C48), so an alert then is
 * a false alarm. Only [BootDownReason.NO_WIFI] waits; after [BOOT_GRACE_MS] the alert is posted as before.
 */
object BootAlertPolicy {
    /** 📐 chosen, not measured: Wi-Fi normally associates well inside this after a boot. */
    const val BOOT_GRACE_MS = 90_000L

    enum class Action { POST, DEFER }

    fun decide(reason: BootDownReason, sinceBootCompletedMs: Long): Action =
        if (reason == BootDownReason.NO_WIFI && sinceBootCompletedMs < BOOT_GRACE_MS) Action.DEFER else Action.POST
}

/**
 * A boot alert that was held back and is still owed if the recorder is down once the grace has passed. In memory only:
 * the keep-alive's own recorder-down alert (RecorderDownAlertPolicy) is the backstop if the process is restarted.
 */
class DeferredBootAlert {
    private val bootAt = java.util.concurrent.atomic.AtomicLong(NONE)

    fun defer(bootCompletedAtMs: Long) { bootAt.set(bootCompletedAtMs) }

    val isDeferred: Boolean get() = bootAt.get() != NONE

    fun cancel() { bootAt.set(NONE) }

    /** A due alert that could not be posted (the keep-alive was stopping): owed again at once, never consumed (G07-B r2b N3). */
    fun putBack(nowMs: Long) { bootAt.compareAndSet(NONE, nowMs - BootAlertPolicy.BOOT_GRACE_MS) }

    /** One keep-alive tick: true when the held-back alert is now due and should be posted (once, even if two ticks race). */
    fun dueOnTick(recorderAlive: Boolean, nowMs: Long): Boolean {
        val at = bootAt.get()
        if (at == NONE) return false
        if (recorderAlive) { bootAt.compareAndSet(at, NONE); return false }
        if (nowMs - at < BootAlertPolicy.BOOT_GRACE_MS) return false
        return bootAt.compareAndSet(at, NONE)
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        val shared = DeferredBootAlert()
    }
}
