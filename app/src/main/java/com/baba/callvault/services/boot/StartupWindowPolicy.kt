/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.RecorderDownAlertPolicy

/**
 * BabApps #538 (design 2026-12-08-design-boot-notices.md section 4.2): the pure rules of the one per-boot start-up window. Nothing here reads
 * the phone, so every rule is a JVM test.
 *
 * After a restart the recorder usually needs more than one bring-up run (Wi-Fi is still joining, Shizuku is starting, Android's own prompt
 * is up), so a "calls are not being recorded" notice then is a false alarm that takes itself down a minute later. The window holds the notices
 * that start-up resolves by itself, and tells the real failure once, for its cause, when the window ends.
 *
 * Every number is 📐 CALCULATED from ONE OnePlus 12 boot (Android 16, 2026-12-08), never measured on a population: that boot reached READY
 * 58 s after the main process started (the notification dump gives the main process at 26.5 s and 4720 "Ready" at 83.7 s since boot) after
 * three bring-up attempts. The ready step logs the real time-to-ready on an always-on line (`SW_READY_AFTER`) so these numbers can be
 * tuned from field reports; tools/device-checks/boot-notices-check.sh measures them on the emulators.
 */
object StartupWindowPolicy {
    /**
     * 📐 CALCULATED: about twice the 58 s one phone needed. It holds the existing Wi-Fi association grace (90 s, the old BootAlertPolicy
     * number, itself chosen and not measured) plus one bounded 24 s run, and at the keep-alive's one-minute rhythm at least two full runs fit inside it.
     */
    const val STARTUP_GRACE_MS = 120_000L

    /**
     * 📐 CALCULATED. Time alone is fooled by Doze and by a process that was not running (the reason the R1 alert counts ticks too), so the
     * window ends on time only after at least this many bring-up runs have really ended failed. A "run" is one RecorderBackend.ensureRunning result.
     */
    const val MIN_FAILED_RUNS = 2

    /**
     * 📐 CALCULATED: the existing generic alert already waits this long (3 minutes), so however few runs happened nothing is held longer than that.
     * One number, not two.
     */
    const val HARD_CAP_MS = RecorderDownAlertPolicy.GRACE_MS

    /** Why a window ended; each is one always-on line. */
    enum class Close {
        /** The recorder came up: whatever was held is dropped. */
        READY,

        /** [STARTUP_GRACE_MS] over and [MIN_FAILED_RUNS] runs failed: the one notice for the cause. */
        TIMED_OUT,

        /** [HARD_CAP_MS] over, however few runs happened (Doze, a dead process). */
        HARD_CAP,

        /** A cause start-up cannot fix: told at once. */
        PROVEN_CAUSE,

        /** A call's own bring-up failed inside the window: told at once, during the call. */
        CALL_BRINGUP_FAILED,

        /** Recording was switched off, or "only during calls" idles: nothing is told. */
        SWITCHED_OFF,
        ;

        /** Whether a notice for the cause follows the close. */
        val tells: Boolean get() = this != READY && this != SWITCHED_OFF
    }

    /** The notices a window can hold back, by the id they would have had. Never text. */
    enum class Held(val id: Int) {
        /** 4716 "Calls are not being recorded" from the boot service, the Wi-Fi hold and the Shizuku first bind. */
        RECORDER_DOWN(4716),

        /** 4719, Android forgot the pairing. */
        PAIRING_LOST(4719),

        /** 4739 in its "check it" form (the state could not be read). */
        WD_CHECK(4739),
    }

    /** How a cause is treated by the window. */
    enum class CauseClass {
        /** Start-up resolves it, so the notice is held. */
        STARTUP,

        /** Nothing at boot can fix it: told at once and the window closes. */
        PROVEN,

        /** Not a down cause (ready, or armed between calls): never held. */
        NOT_DOWN,
    }

    /**
     * Every [ReadinessNotice] has a class (a test fails when a new value has none). A null cause (unreadable) is held: an unknown is never proof.
     * WD `UNKNOWN`/`NO_INFO` (Android 17 hides the switches) never reaches here as a proven cause: the notices that name it are [Held.WD_CHECK].
     */
    fun classify(notice: ReadinessNotice?): CauseClass = when (notice) {
        null -> CauseClass.STARTUP
        ReadinessNotice.STARTING, ReadinessNotice.STUCK,
        ReadinessNotice.NEEDS_WIFI, ReadinessNotice.NEEDS_WIFI_TO_RESTART, ReadinessNotice.NEEDS_WIFI_ADBD_STOPPED,
        ReadinessNotice.WIFI_UP_ALLOW_PROMPT,
        ReadinessNotice.SHIZUKU_NOT_RUNNING, ReadinessNotice.SHIZUKU_NO_BIND, ReadinessNotice.SHIZUKU_KILLED,
        ReadinessNotice.PAIRING_LOST -> CauseClass.STARTUP
        ReadinessNotice.MIC_OFF, ReadinessNotice.PHONE_PERMISSION_OFF, ReadinessNotice.AUTO_BLOCKER,
        ReadinessNotice.NO_DEBUGGING, ReadinessNotice.WD_OFF_BY_USER, ReadinessNotice.SHIZUKU_NO_PERMISSION -> CauseClass.PROVEN
        ReadinessNotice.READY, ReadinessNotice.READY_OFFLINE_PAUSED,
        ReadinessNotice.ARMED_FOR_CALLS, ReadinessNotice.ARMED_FOR_CALLS_NO_WIFI, ReadinessNotice.ARMED_CHECKING,
        ReadinessNotice.ARMED_NETWORK_UNREADABLE, ReadinessNotice.ARMED_NEEDS_ALLOW -> CauseClass.NOT_DOWN
    }

    /** The close a window owes now, from its age and its failed runs; null while it may still hold. */
    fun dueClose(elapsedMs: Long, failedRuns: Int): Close? = when {
        elapsedMs >= HARD_CAP_MS -> Close.HARD_CAP
        elapsedMs >= STARTUP_GRACE_MS && failedRuns >= MIN_FAILED_RUNS -> Close.TIMED_OUT
        else -> null
    }

    /** The one notice that follows a close that tells (section 4.4): never two. */
    enum class EndNotice { PAIRING_LOST_4719, WD_SWITCH_ON_4739, WD_CHECK_4739, RECORDER_DOWN_4716 }

    /**
     * 4719 for a lost pairing (it says what to do: pair again), 4739 only when Wireless debugging is PROVEN off and a 4739 was held (the write is
     * blocked, the user must switch it on), the "check it" 4739 when it was held and Wireless debugging still cannot be read (Android 17 hides it) and no better
     * cause is named, 4716 with the cause's words otherwise.
     */
    fun endNotice(cause: ReadinessNotice?, wdCheckHeld: Boolean, wdProvenOff: Boolean, wdUnreadable: Boolean = false): EndNotice = when {
        cause == ReadinessNotice.PAIRING_LOST -> EndNotice.PAIRING_LOST_4719
        wdCheckHeld && wdProvenOff -> EndNotice.WD_SWITCH_ON_4739
        wdCheckHeld && wdUnreadable && (cause == null || cause == ReadinessNotice.STARTING || cause == ReadinessNotice.STUCK) -> EndNotice.WD_CHECK_4739
        else -> EndNotice.RECORDER_DOWN_4716
    }

    /**
     * Whether a saved window belongs to this boot. The boot count when both are readable; the boot's wall clock within the clock tolerance when the
     * count is not; an uptime that went backwards is a new boot. A clock changed mid-boot only makes the window look new, which holds for 3 minutes at worst.
     */
    fun isSameBoot(storedBootCount: Int, storedBootWallMs: Long, storedOpenedAtElapsedMs: Long, bootCount: Int, bootWallMs: Long, elapsedMs: Long): Boolean = when {
        elapsedMs < storedOpenedAtElapsedMs -> false
        storedBootCount >= 0 && bootCount >= 0 -> storedBootCount == bootCount
        storedBootCount < 0 && bootCount < 0 -> BootUnlockGap.clockUnmoved(storedBootWallMs, bootWallMs)
        else -> false
    }
}
