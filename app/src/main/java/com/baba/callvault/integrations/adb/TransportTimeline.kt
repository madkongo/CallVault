/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.usage.UsageStatsManager
import android.content.Context
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import android.os.PowerManager

/**
 * An always-on timeline of what the recorder depends on, one line per change — written whether or not debug logging
 * is on, into the same file as [UsbDebuggingEvents] (and so into every debug report).
 *
 * Why: on the Honor BVL-N59 (2026-11-04) a call at 15:41 was missed and the report could not say why — debug logging
 * was off, and the phone's own system log held nothing newer than its last boot. This records, as it happens: the
 * recorder alive or not, adbd, USB debugging (as the recorder reads it), Wireless debugging, Wi-Fi, the screen and the
 * lock, the off-Wi-Fi listener; and each relaunch attempt with its result. Only changes are written, so a quiet day
 * costs a handful of lines.
 */
object TransportTimeline {

    @Volatile private var last: String? = null

    /** Everything one line says. Plain values so the wording and the change rule are testable without a phone. */
    data class Facts(
        val recorderAlive: Boolean,
        val adbd: SafeLine,
        val usb: String,
        val usbShell: String,
        val wirelessDebugging: Boolean,
        val wifi: String,
        val offlinePortArmed: Boolean,
        val screen: String,
        val locked: Boolean,
        val chargeOnlyAdb: String,
        /** Battery Saver or an OEM extreme saver (review R52). */
        val powerSave: Boolean,
        /** On the battery-optimisation whitelist (review R5). */
        val batteryExempt: Boolean,
        /** "Restricted" background use (review R5). */
        val backgroundRestricted: Boolean,
        /** App standby bucket is RESTRICTED (review R5). */
        val bucketRestricted: Boolean,
        /** `sys.usb.config` as the app can read it, or `(unreadable)`. */
        val usbConfig: SafeLine = SafeLine.of(AdbLines.UNREADABLE),
        /** `sys.usb.state` as the app can read it, or `(unreadable)`. */
        val usbState: SafeLine = SafeLine.of(AdbLines.UNREADABLE),
    )

    /** Writes the current state if it differs from the last one written. [why] says what prompted the look. */
    fun snapshot(context: Context, recorderAlive: Boolean, why: SafeLine) {
        val facts = factsOf(context, recorderAlive)
        val key = changeKey(facts)
        if (key == last) return
        last = key
        UsbDebuggingEvents.record(context, SafeLine.of(AdbLines.TIMELINE_SNAPSHOT, Arg.line(why), Arg.line(render(facts))))
    }

    /** [snapshot] with the reason as text: only the words the keep-alive uses are kept, any other reads `<other>`. */
    @LegacyAlwaysOnLine
    fun snapshot(context: Context, recorderAlive: Boolean, why: String) = snapshot(
        context, recorderAlive,
        SafeLine.of(
            when (why) {
                "tick" -> AdbLines.SNAPSHOT_WHY_TICK
                "screen" -> AdbLines.SNAPSHOT_WHY_SCREEN
                "death" -> AdbLines.SNAPSHOT_WHY_DEATH
                "relaunch" -> AdbLines.SNAPSHOT_WHY_RELAUNCH
                else -> AdbLines.WORD_OTHER
            },
        ),
    )

    /**
     * What the phone says about the transport at the moment the recorder died (GH #89): `init.svc.adbd`,
     * `sys.usb.config` and `sys.usb.state`, each "(unreadable)" when an app cannot read it (the readers say so themselves).
     */
    fun deathLine(adbd: SafeLine, usbConfig: SafeLine, usbState: SafeLine, label: SafeLine = SafeLine.of(AdbLines.DEATH_LABEL_DIED)): SafeLine =
        SafeLine.of(AdbLines.DEATH_LINE, Arg.line(label), Arg.line(adbd), Arg.line(usbConfig), Arg.line(usbState))

    /** Writes [deathLine] from the live properties. Reads three properties; cheap. */
    fun recorderDied(context: Context, label: SafeLine = SafeLine.of(AdbLines.DEATH_LABEL_DIED)) {
        val died: SafeLine = deathLine(
            label = label,
            // The enum plus the raw string: "restarting", "" and an unreadable property all fold into UNKNOWN.
            adbd = AdbShell.adbdDescribedForReport(),
            usbConfig = AdbShell.systemPropertyForReport("sys.usb.config"),
            usbState = AdbShell.systemPropertyForReport("sys.usb.state"),
        )
        event(context, died)
    }

    /** [recorderDied] with the label as text: the one other label the keep-alive uses, anything else reads `recorder died`. */
    @LegacyAlwaysOnLine
    fun recorderDied(context: Context, label: String) = recorderDied(
        context,
        SafeLine.of(if (label == "recorder down (first seen by the keep-alive tick)") AdbLines.DEATH_LABEL_FIRST_SEEN else AdbLines.DEATH_LABEL_DIED),
    )

    /** [event] for a [SafeLine]: `event: <line>`, the same bytes as the String form. */
    fun event(context: Context, line: SafeLine) = UsbDebuggingEvents.record(context, SafeLine.of(AdbLines.EVENT, Arg.line(line)))

    /** A one-off event: a death, a relaunch and its outcome, a decision not to try. */
    @LegacyAlwaysOnLine
    fun event(context: Context, text: String) = UsbDebuggingEvents.record(context, "event: $text")

    /**
     * What decides whether a new line is written. The screen is left out (review R51): each lock or unlock used to add
     * about six lines and pushed older history out of the 128 KB file in a day or two. Screen changes still have their
     * own event line, and the line that IS written carries the screen as it was then.
     */
    internal fun changeKey(f: Facts): String = render(f.copy(screen = "", locked = false)).render()

    /** The state line as a typed line: every part is a closed word, a flag, an enum of ours or a nested typed line. */
    internal fun render(f: Facts): SafeLine {
        val screen = if (f.screen.isEmpty()) AdbWords.word(AdbLines.WORD_EMPTY)
        else Arg.line(SafeLine.of(AdbLines.TIMELINE_SCREEN, AdbWords.screen(f.screen), AdbWords.word(if (f.locked) AdbLines.TIMELINE_LOCKED else AdbLines.WORD_EMPTY)))
        return SafeLine.of(
            AdbLines.TIMELINE_STATE,
            AdbWords.word(if (f.recorderAlive) AdbLines.WORD_ALIVE else AdbLines.WORD_DOWN),
            Arg.line(f.adbd),
            AdbWords.named<UsbDebuggingState>(f.usb), AdbWords.shellRead(f.usbShell),
            AdbWords.onOff(f.wirelessDebugging), AdbWords.named<WifiState>(f.wifi),
            AdbWords.word(if (f.offlinePortArmed) AdbLines.WORD_ARMED else AdbLines.WORD_NONE), screen,
            AdbWords.chargingAdb(f.chargeOnlyAdb),
            AdbWords.word(if (f.powerSave) AdbLines.WORD_ON_CAPS else AdbLines.WORD_OFF),
            AdbWords.word(if (f.batteryExempt) AdbLines.WORD_EXEMPT else AdbLines.WORD_ON_CAPS),
            AdbWords.word(if (f.backgroundRestricted) AdbLines.WORD_YES else AdbLines.WORD_NO),
            AdbWords.word(if (f.bucketRestricted) AdbLines.WORD_RESTRICTED else AdbLines.WORD_OK),
            Arg.line(f.usbConfig), Arg.line(f.usbState),
        )
    }

    private fun factsOf(context: Context, alive: Boolean): Facts {
        val power = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        val keyguard = runCatching { context.getSystemService(KeyguardManager::class.java) }.getOrNull()
        val screen = when (runCatching { power?.isInteractive }.getOrNull()) {
            true -> "on"
            false -> "off"
            null -> "?"
        }
        return Facts(
            recorderAlive = alive,
            adbd = AdbShell.adbdDescribedForReport(),
            usb = AdbShell.usbDebuggingState(context).toString(),
            usbShell = UsbDebuggingShellRead.describe(recorderAlive = alive),
            wirelessDebugging = AdbShell.isWirelessDebuggingEnabled(context),
            wifi = WifiState.of(context).toString(),
            offlinePortArmed = runCatching { AdbShell.isLoopbackArmed(context) }.getOrDefault(false),
            screen = screen,
            locked = runCatching { keyguard?.isKeyguardLocked }.getOrNull() == true,
            chargeOnlyAdb = (UsbOffSnapshot.chargingAdb(context) ?: "absent").toString(),
            powerSave = runCatching { power?.isPowerSaveMode }.getOrNull() == true,
            // A failed read must not look like a loss: assume fine, since this only feeds a log line.
            batteryExempt = runCatching { power?.isIgnoringBatteryOptimizations(context.packageName) }.getOrNull() != false,
            backgroundRestricted = runCatching {
                context.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
            }.getOrNull() == true,
            bucketRestricted = runCatching {
                context.getSystemService(UsageStatsManager::class.java)?.appStandbyBucket
            }.getOrNull() == UsageStatsManager.STANDBY_BUCKET_RESTRICTED,
            usbConfig = AdbShell.systemPropertyForReport("sys.usb.config"),
            usbState = AdbShell.systemPropertyForReport("sys.usb.state"),
        )
    }
}
