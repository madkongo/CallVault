/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/** What a read of Samsung's `rampart_blocked_adb_cmd` came to. */
enum class AutoBlockerKeyRead {
    /** The key reads 1: Samsung's AdbService turns USB and Wireless debugging off whenever either changes. */
    ON,

    /** The key reads 0. */
    OFF,

    /** The key does not exist in Settings.Secure (Android's own default for it is 0). */
    ABSENT,

    /** An app may not read it (a hidden key: SecurityException) or the read failed. */
    UNREADABLE,
}

/** What CallVault concludes about Samsung Auto Blocker (BabApps #418). */
enum class AutoBlockerVerdict(val blocking: Boolean, val text: String) {
    /** The key itself reads 1. */
    CONFIRMED(true, "ON (the rampart_blocked_adb_cmd key reads 1)"),

    /**
     * The key cannot be read by an app, the phone has Samsung's Auto Blocker package, and a debugging switch we turned on was
     * undone (adbd stayed stopped after our own successful write) recently.
     */
    INFERRED(true, "ON, inferred (the key is not readable here, this phone has Samsung's Auto Blocker, and adbd stayed stopped after our own switch-on)"),

    /** The key says off. */
    NOT_BLOCKING(false, "off"),

    /** Nothing says it is on: not a Samsung phone with Auto Blocker, or no symptom (or an old one). */
    NO_SIGNAL(false, "no sign of it"),
}

/**
 * Pure rule for [AutoBlockerVerdict]: a symptom alone never claims Auto Blocker. It counts only where the key cannot be read
 * AND the phone has Samsung's Auto Blocker package (a probe, not a brand lookup).
 */
object AutoBlockerPolicy {

    /**
     * How long one symptom keeps the inferred verdict. Short enough that a user who turned Auto Blocker off is tried again
     * soon (one relaunch of ~40 s per window, not one a minute); a change of the key or a live recorder ends it at once.
     */
    const val INFER_HOLD_MS = 15 * 60_000L

    fun decide(key: AutoBlockerKeyRead, rampartInstalled: Boolean, symptomAgeMs: Long?): AutoBlockerVerdict = when (key) {
        AutoBlockerKeyRead.ON -> AutoBlockerVerdict.CONFIRMED
        AutoBlockerKeyRead.OFF -> AutoBlockerVerdict.NOT_BLOCKING
        AutoBlockerKeyRead.ABSENT -> if (rampartInstalled) AutoBlockerVerdict.NOT_BLOCKING else AutoBlockerVerdict.NO_SIGNAL
        AutoBlockerKeyRead.UNREADABLE ->
            if (rampartInstalled && symptomAgeMs != null && symptomAgeMs in 0 until INFER_HOLD_MS) AutoBlockerVerdict.INFERRED
            else AutoBlockerVerdict.NO_SIGNAL
    }

    /** Our own switch-on was answered ok and adbd still reads stopped after the wait: the switch did not hold. */
    fun isSymptom(wroteOn: Boolean, adbdAfter: AdbdState): Boolean = wroteOn && adbdAfter == AdbdState.STOPPED
}
