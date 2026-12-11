/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.app.KeyguardManager
import android.content.Context

/** What the platform said about the lock: the three answers the unlock step and the fence both act on. */
enum class LockReading { LOCKED, UNLOCKED, UNKNOWN }

/** Reads `KeyguardManager.isDeviceLocked`; an unreadable lock is [LockReading.UNKNOWN] and is treated as locked. */
object LockState {
    fun read(context: Context): LockReading {
        val km = runCatching { context.getSystemService(KeyguardManager::class.java) }.getOrNull() ?: return LockReading.UNKNOWN
        return runCatching { if (km.isDeviceLocked) LockReading.LOCKED else LockReading.UNLOCKED }.getOrDefault(LockReading.UNKNOWN)
    }
}

/**
 * The second fence (W3-G13 §2.1, §16.4): a notification button that reaches its service on API 30 while the phone reads
 * locked is not applied. Only [LockScreenActions.EXTRA_FROM_NOTIFICATION] intents are judged: the hang-up stop and every
 * other internal command carry no such extra, and an intent sent after the unlock step carries
 * [LockScreenActions.EXTRA_VIA_UNLOCK], which is the platform's own proof and is never refused.
 */
object LockedActionFence {
    enum class Verdict {
        /** Run the command. */
        APPLY,

        /** Locked or unreadable: wait for the unlock broadcast or 500 ms, read again once, then [APPLY] or refuse. */
        SETTLE,
    }

    /** How long a locked read waits for the user-present broadcast before it reads again (C77 lag is about 60 ms). */
    const val SETTLE_MS = 500L

    fun judge(sdk: Int, action: String?, fromNotification: Boolean, viaUnlock: Boolean, reading: () -> LockReading): Verdict = when {
        !LockScreenActions.needsTrampoline(sdk) -> Verdict.APPLY // Android asks for the unlock itself
        !LockScreenActions.requiresUnlock(action) -> Verdict.APPLY
        viaUnlock || !fromNotification -> Verdict.APPLY
        reading() == LockReading.UNLOCKED -> Verdict.APPLY
        else -> Verdict.SETTLE
    }

    /** After the settle: only a positive unlocked reading applies; locked or unreadable refuses. */
    fun afterSettle(reading: LockReading): Boolean = reading == LockReading.UNLOCKED
}
