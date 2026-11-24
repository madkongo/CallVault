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

/**
 * What CallVault concludes about Samsung Auto Blocker (BabApps #418).
 *
 * [blocking] is the ONLY thing that makes CallVault stop writing the debugging switches: the key itself, or the paired off.
 * [named] says whether the user is told. An [INFERRED] verdict names it with uncertain words and changes nothing else: the
 * evidence (Samsung's package is on every One UI 6+ phone, and adbd stayed stopped after our switch-on) is also what the
 * network prompt, a slow adbd, a Wi-Fi drop or Knox produce.
 */
enum class AutoBlockerVerdict(val blocking: Boolean, val named: Boolean, val text: String) {
    /** The key itself reads 1. */
    CONFIRMED(true, true, "ON (the rampart_blocked_adb_cmd key reads 1)"),

    /**
     * The key cannot be read, Samsung's package is there, and USB debugging AND Wireless debugging were both forced off within
     * moments of each other right after our own switch-on: Samsung's AdbService does exactly that, and nothing else does.
     */
    PAIRED_OFF(true, true, "ON, observed (both debugging switches were forced off together right after our own switch-on; the key is not readable here)"),

    /**
     * The key cannot be read, Samsung's package is there, and a switch we turned on was undone (adbd stayed stopped after
     * our own successful write) recently. Possible, not proven.
     */
    INFERRED(false, true, "possibly ON (the key is not readable here, this phone has Samsung's Auto Blocker, and adbd stayed stopped after our own switch-on)"),

    /** The key says off. */
    NOT_BLOCKING(false, false, "off"),

    /** Nothing says it is on: not a Samsung phone with Auto Blocker, or no symptom (or an old one). */
    NO_SIGNAL(false, false, "no sign of it"),
}

/**
 * Pure rule for [AutoBlockerVerdict]: a symptom alone never stands anything down. Evidence counts only where the key cannot be
 * read AND the phone has Samsung's Auto Blocker package (a probe, not a brand lookup).
 */
object AutoBlockerPolicy {

    /**
     * How long one symptom keeps the inferred verdict, and one paired off the observed one. Short enough that a user who turned
     * Auto Blocker off is tried again soon; a change of the key or a live recorder ends it at once.
     */
    const val INFER_HOLD_MS = 15 * 60_000L

    fun decide(
        key: AutoBlockerKeyRead,
        rampartInstalled: Boolean,
        symptomAgeMs: Long?,
        pairedOffAgeMs: Long? = null,
    ): AutoBlockerVerdict {
        fun fresh(age: Long?) = age != null && age in 0 until INFER_HOLD_MS
        return when (key) {
            AutoBlockerKeyRead.ON -> AutoBlockerVerdict.CONFIRMED
            AutoBlockerKeyRead.OFF -> AutoBlockerVerdict.NOT_BLOCKING
            AutoBlockerKeyRead.ABSENT -> if (rampartInstalled) AutoBlockerVerdict.NOT_BLOCKING else AutoBlockerVerdict.NO_SIGNAL
            AutoBlockerKeyRead.UNREADABLE -> when {
                rampartInstalled && fresh(pairedOffAgeMs) -> AutoBlockerVerdict.PAIRED_OFF
                rampartInstalled && fresh(symptomAgeMs) -> AutoBlockerVerdict.INFERRED
                else -> AutoBlockerVerdict.NO_SIGNAL
            }
        }
    }

    /** Our own switch-on was answered ok and adbd still reads stopped after the wait: the switch did not hold. */
    fun isSymptom(wroteOn: Boolean, adbdAfter: AdbdState): Boolean = wroteOn && adbdAfter == AdbdState.STOPPED
}

/**
 * The paired off: Samsung's AdbService turns USB AND Wireless debugging off together (within a few ms) whenever either changes
 * while the key is 1. Fed from the two switch observers (cheap, no I/O, any thread). A pair counts only right after a
 * switch-on of ours: a user turning both off by hand does not do it within [PAIR_WINDOW_MS] right after our write.
 */
class PairedOffDetector(private val pairWindowMs: Long = PAIR_WINDOW_MS) {
    private var usbAtMs = -1L
    private var wdAtMs = -1L

    /**
     * True when this event completes a pair that follows a switch-on of ours ([ownOnWriteRecent]). An event counts only if the
     * switch it is about READS off at that moment ([thisReadsOff]): our own switch-on write is itself a change event, and it
     * reads on. The pair is completed only while the other switch reads off too ([otherReadsOff]).
     */
    @Synchronized
    fun onSwitchChanged(isUsb: Boolean, atMs: Long, ownOnWriteRecent: Boolean, thisReadsOff: Boolean, otherReadsOff: Boolean): Boolean {
        if (!thisReadsOff) return false
        if (isUsb) usbAtMs = atMs else wdAtMs = atMs
        val paired = usbAtMs >= 0 && wdAtMs >= 0 && kotlin.math.abs(usbAtMs - wdAtMs) <= pairWindowMs
        return paired && otherReadsOff && ownOnWriteRecent
    }

    @Synchronized
    fun reset() { usbAtMs = -1L; wdAtMs = -1L }

    companion object {
        /** The field log shows both within 30 ms; 300 ms leaves room for a slow observer delivery. */
        const val PAIR_WINDOW_MS = 300L
    }
}
