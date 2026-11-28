/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import android.os.UserManager

/**
 * The first unlock of this boot (BabApps #463; G04-E reuses this, never a second one). The signal is BOOT_COMPLETED, which Android delivers
 * only after the user unlocked the phone once, confirmed with [UserManager.isUserUnlocked]. Kept in memory: a process that dies loses it, and
 * then no off is read as an unlock revert (the off goes through the ordinary attribution, which asks).
 */
object FirstUnlock {
    /** An off this soon after the first unlock, following our own on of this boot, is the OnePlus revert (OP9: 18 s after our restore). */
    const val REVERT_WINDOW_MS = 60_000L

    /** When BOOT_COMPLETED came with the user unlocked (elapsed realtime), -1 when not noted. A process never spans a boot, so no boot count is needed. */
    @Volatile private var unlockedAtElapsed = -1L

    /** BOOT_COMPLETED came while the user did not read unlocked: an unknown, said by [describe]. */
    @Volatile private var unconfirmed = false

    /** Test seam: whether the user has unlocked. Production asks UserManager. */
    @Volatile internal var unlockedCheck: (Context) -> Boolean = { c ->
        c.getSystemService(UserManager::class.java)?.isUserUnlocked == true
    }

    /**
     * BOOT_COMPLETED arrived (the boot receiver, on the main looper: memory only, no disk; the watch thread says it in the always-on log when it
     * uses it, see [describe]). True when the unlock is confirmed and noted. An unconfirmed one is kept as an unknown: no unlock revert is read.
     */
    fun onBootCompleted(context: Context, nowElapsed: Long = SystemClock.elapsedRealtime()): Boolean {
        val unlocked = runCatching { unlockedCheck(context.applicationContext) }.getOrDefault(false)
        if (!unlocked) { unconfirmed = true; return false }
        unlockedAtElapsed = nowElapsed
        unconfirmed = false
        return true
    }

    /** Whether [nowElapsed] is within [REVERT_WINDOW_MS] after the noted first unlock. */
    fun withinRevertWindow(nowElapsed: Long): Boolean {
        val at = unlockedAtElapsed
        return at >= 0 && nowElapsed - at in 0..REVERT_WINDOW_MS
    }

    /** The words for the always-on line of an off judged against the first unlock: no numbers but times. */
    fun describe(nowElapsed: Long): String {
        val at = unlockedAtElapsed
        return when {
            at >= 0 -> "first unlock ${(nowElapsed - at) / 1000} s ago (window ${REVERT_WINDOW_MS / 1000} s)"
            unconfirmed -> "boot completed but the user did not read unlocked then: no unlock revert is read"
            else -> "no first unlock noted in this process"
        }
    }

    /** What is known of the first unlock, as a constant (the always-on line logs its name; [describe] holds the words). */
    enum class Known { NOTED, UNCONFIRMED, NOT_NOTED }

    fun known(): Known = when {
        unlockedAtElapsed >= 0 -> Known.NOTED
        unconfirmed -> Known.UNCONFIRMED
        else -> Known.NOT_NOTED
    }

    /** Whole seconds from the noted first unlock to [nowElapsed], or -1 when none is noted. */
    fun secondsSince(nowElapsed: Long): Long = unlockedAtElapsed.let { if (it >= 0) (nowElapsed - it) / 1000 else -1L }

    /** Android's boot count, -1 when unreadable. Off the main thread (a provider read). */
    fun bootCount(context: Context): Int =
        runCatching { android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    internal fun forgetForTest() { unlockedAtElapsed = -1L; unconfirmed = false }
}
