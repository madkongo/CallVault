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

    /**
     * Not blocking yet, but armed (design W1-G04 §2.3, #418): the shell read `rampart_blocked_adb_cmd=1` while a recorder still lives (an Auto
     * Blocker turned on later lets adbd run until the next switch change), or read it 0 with "Turn on automatically" on (One UI 8.5+ turns it
     * back on 30 minutes after it is turned off). Told BEFORE the block lands; nothing stands down on it.
     */
    ARMED_WARN(false, true, "armed, not blocking yet (the shell reads Auto Blocker on with a recorder still alive, or set to turn itself back on)"),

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

    /**
     * How long a shell read of `blocked=1` taken while the recorder lived confirms the block once the recorder is gone. The shell is asked
     * every [AutoBlocker.SHELL_READ_EVERY_MS] while a recorder lives, so the last read before a death is at most that old: this keeps the
     * confirmation for at least [INFER_HOLD_MS] after the death, then the ordinary rules try again. 📐 Chosen, not measured.
     */
    const val SHELL_CONFIRM_HOLD_MS = 30 * 60_000L + INFER_HOLD_MS

    /**
     * @param shell the last shell read, parsed; null when there is none. Used only when it is from [currentBoot] (another boot's read is
     *   ignored) and the phone has Samsung's package.
     * @param recorderAlive a recorder is connected right now: a `blocked=1` read then only arms (adbd still runs until the next change).
     */
    fun decide(
        key: AutoBlockerKeyRead,
        rampartInstalled: Boolean,
        symptomAgeMs: Long?,
        pairedOffAgeMs: Long? = null,
        shell: AutoBlockerShellRead? = null,
        currentBoot: Int = -1,
        recorderAlive: Boolean = false,
        nowWallMs: Long = 0L,
    ): AutoBlockerVerdict {
        fun fresh(age: Long?) = age != null && age in 0 until INFER_HOLD_MS
        val s = shell?.takeIf { rampartInstalled && it.isFromBoot(currentBoot) }
        val shellBlocked = s?.blockedAdbCmd == 1
        val shellArmedAuto = s != null && s.blockedAdbCmd == 0 && s.autoEnable == 1
        val shellConfirms = s != null && shellBlocked && !recorderAlive && nowWallMs - s.atWall in 0 until SHELL_CONFIRM_HOLD_MS
        return when (key) {
            AutoBlockerKeyRead.ON -> AutoBlockerVerdict.CONFIRMED
            // The key reads 0 now: not blocking, but "Turn on automatically" turns it back on.
            AutoBlockerKeyRead.OFF -> if (shellArmedAuto) AutoBlockerVerdict.ARMED_WARN else AutoBlockerVerdict.NOT_BLOCKING
            AutoBlockerKeyRead.ABSENT, AutoBlockerKeyRead.UNREADABLE -> when {
                rampartInstalled && key == AutoBlockerKeyRead.UNREADABLE && fresh(pairedOffAgeMs) -> AutoBlockerVerdict.PAIRED_OFF
                shellConfirms -> AutoBlockerVerdict.CONFIRMED
                shellBlocked && recorderAlive -> AutoBlockerVerdict.ARMED_WARN
                rampartInstalled && key == AutoBlockerKeyRead.UNREADABLE && fresh(symptomAgeMs) -> AutoBlockerVerdict.INFERRED
                shellArmedAuto -> AutoBlockerVerdict.ARMED_WARN
                key == AutoBlockerKeyRead.ABSENT -> if (rampartInstalled) AutoBlockerVerdict.NOT_BLOCKING else AutoBlockerVerdict.NO_SIGNAL
                else -> AutoBlockerVerdict.NO_SIGNAL
            }
        }
    }

    /** Our own switch-on was answered ok and adbd still reads stopped after the wait: the switch did not hold. */
    fun isSymptom(wroteOn: Boolean, adbdAfter: AdbdState): Boolean = wroteOn && adbdAfter == AdbdState.STOPPED
}

/**
 * The shell's read of Samsung's three Auto Blocker keys (#418/N2-068), parsed: 1 or 0, or null when the shell could not read one.
 * [atWall] is when it was taken (wall clock), [bootCount] the boot it was taken in (-1 when the phone keeps no boot count).
 */
data class AutoBlockerShellRead(val blockedAdbCmd: Int?, val autoEnable: Int?, val mainSwitch: Int?, val atWall: Long, val bootCount: Int) {
    /** Only a read from the boot we are in counts: another boot's read, or one with no boot count, says nothing about now. */
    fun isFromBoot(current: Int): Boolean = bootCount >= 0 && bootCount == current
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
