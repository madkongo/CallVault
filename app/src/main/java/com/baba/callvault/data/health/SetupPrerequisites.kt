/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.ShizukuStatus
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.integrations.adb.AdbdState
import com.baba.callvault.integrations.adb.DeveloperOptions
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.storage.FolderCheckPolicy
import com.baba.callvault.system.storage.FolderCheckState
import com.baba.callvault.system.storage.RecordingFolderCheck

/** A user-owned condition that must hold for a call to be recordable at all. */
enum class Prerequisite {
    RECORDING_FOLDER,

    /**
     * A recording folder is set but measured as gone: deleted, its grant revoked, its SD card removed (review C98).
     * Unlike the others, a call in this state is NOT lost: it is kept inside CallVault and saved to the folder once
     * one is usable again (review N5), so it is never reported as a missed call ([leavesCallUnrecorded]).
     */
    FOLDER_UNAVAILABLE,
    ADB_PAIRING,
    DEVELOPER_OPTIONS,
    SECURE_SETTINGS_GRANT,

    /**
     * Shizuku is not installed, not running, or has not allowed CallVault — in Shizuku mode.
     *
     * User-owned like the rest: Shizuku does not survive a reboot and has to be started again, which
     * makes "Shizuku is not running" a real and fixable reason a call went unrecorded rather than a
     * mystery to be blamed on the app.
     */
    SHIZUKU,

    /**
     * Shizuku did not answer in time (hung, stopped by a signal, or no fresh reading on the main thread). UNKNOWN, never "not running":
     * Home says it is not answering, and a call is never reported as missed because of it ([leavesCallUnrecorded] is false).
     */
    SHIZUKU_NOT_ANSWERING,
}

/**
 * The single definition of "is this setup capable of recording right now", shared by
 * [com.baba.callvault.ui.viewmodels.HomeViewModel.computeStatus] (which maps the result onto its
 * `HomeStatus` enum for the card) and [com.baba.callvault.services.call.CallSessionManager] (which
 * uses it to report a call precisely instead of leaving it to the gap sweep to infer later).
 *
 * Every condition here is USER-OWNED: a missing recording folder, an ADB pairing never completed, the
 * Developer options master toggle off, or the WRITE_SECURE_SETTINGS grant gone while there is no live
 * daemon to fall back on. These are deliberate or environmental facts, not a symptom of the daemon
 * failing on its own — that distinction is why a call in a window where [missing] is non-null EXCUSES
 * the call, while a live daemon dying with every prerequisite intact must never be excused by this
 * check. Daemon liveness ([RecorderConnection.isConnected]) is intentionally examined only as a
 * fallback for the last condition, exactly as `computeStatus()` already did — never as a check of its
 * own, and never in a way that hides a daemon that died on its own.
 */
object SetupPrerequisites {

    /**
     * Whether Home should try to restore WRITE_SECURE_SETTINGS. Built-in mode only: the grant exists to switch
     * Wireless debugging on, which Shizuku mode never does (see [missing]). In Shizuku mode the attempt could
     * never land either, as there is no CallVault ADB connection to grant it over, yet it ran a 12 s network
     * search on every Home refresh (Samsung S24 Ultra, Android 17, Shizuku as root; report 2026-11-06).
     */
    fun shouldHealGrant(hasGrant: Boolean, mode: PrivilegedMode): Boolean = !hasGrant && !mode.needsShizuku

    /**
     * The first missing prerequisite, in the same precedence
     * [com.baba.callvault.ui.viewmodels.HomeViewModel.computeStatus] checks them, or null when all
     * are met. Synchronous, cheap reads only — no I/O, no daemon launch.
     */
    fun missing(context: Context): Prerequisite? {
        val preferences = AppPreferences(context)
        val mode = preferences.getPrivilegedMode()
        val folderUri = preferences.getRecordingFolderUri()
        val hasGrant = AdbShell.hasWriteSecureSettings(context)
        val daemonConnected = RecorderConnection.isConnected
        // Wireless debugging is judged only when the grant is missing and the recorder is down (W3-G08 §5.2, R6): with the app's read hidden
        // (Android 17 QPR3) and no shell answer, "it is off" is not known, so no claim is made and Home reaches the recorder-down status.
        val judgesGrant = !mode.needsShizuku && !hasGrant && !daemonConnected
        val wd = if (judgesGrant) WirelessDebuggingReading.stateWithoutBlocking(context) else null
        return firstMissing(
            mode = mode,
            hasFolder = folderUri != null,
            // The stored measurement, not a new one: a SharedPreferences read (review C98). Measured off the main
            // thread by RecordingFolderCheck at app start, on Home, on the keep-alive tick and when a call finds
            // the folder unusable.
            folderUri = folderUri?.toString(),
            folderMeasurement = RecordingFolderCheck.cached(context),
            isPaired = preferences.isAdbPaired(),
            // isExplicitlyDisabled (not !isEnabled): an absent/unreadable global must not read as
            // missing on a ROM that doesn't expose the setting — see DeveloperOptions' own doc comment.
            devOptionsDisabled = DeveloperOptions.isExplicitlyDisabled(context),
            hasSecureSettings = hasGrant,
            daemonConnected = daemonConnected,
            // Only consulted in Shizuku mode, and cheap: three local checks, no I/O.
            shizuku = if (mode.needsShizuku) RecorderBackend.shizukuStatus(context) else ShizukuStatus.READY,
            // Cheap reads (a setting and two system properties); only matters when the grant is missing.
            canRelaunchWithoutGrant = judgesGrant && canRelaunchWithoutGrant(
                wirelessDebuggingOn = wd == WdState.ON,
                loopbackArmed = AdbShell.isLoopbackArmed(context),
                adbd = AdbShell.adbdState(),
            ),
            wdReadable = wd == null || wdReadable(wd),
        )
    }

    /**
     * The decision itself, over facts rather than a Context, so it can be tested.
     *
     * **The two modes ask different questions.** A Shizuku user never pairs anything, never turns
     * Wireless debugging on and never grants WRITE_SECURE_SETTINGS; asking those of them would report
     * "not ready" for ever on a phone that records perfectly, and — worse — would *excuse* every missed
     * call as their own doing, which is precisely the reporting this project worked to make honest.
     */
    fun firstMissing(
        mode: PrivilegedMode,
        hasFolder: Boolean,
        isPaired: Boolean,
        devOptionsDisabled: Boolean,
        hasSecureSettings: Boolean,
        daemonConnected: Boolean,
        shizuku: ShizukuStatus,
        canRelaunchWithoutGrant: Boolean = false,
        wdReadable: Boolean = true,
        folderUri: String? = null,
        folderMeasurement: FolderCheckState? = null,
        now: Long = System.currentTimeMillis(),
    ): Prerequisite? {
        // Asked first in both modes: it is about where recordings go, not about privileges.
        if (!hasFolder) return Prerequisite.RECORDING_FOLDER
        privilegeMissing(mode, isPaired, devOptionsDisabled, hasSecureSettings, daemonConnected, shizuku, canRelaunchWithoutGrant, wdReadable)
            ?.let { return it }
        // "Configured" is not "usable" (review C98). Only a confirmed, recent measurement of this same folder counts,
        // so a phone whose folder works, or was never measured, reads exactly as before. Asked AFTER the privileges
        // (review 2026-11-20): a gone folder means calls wait to be saved, a broken recorder means they are not recorded
        // at all, so the broken recorder is what Home shows and what a missed call is put down to.
        if (FolderCheckPolicy.isUnusable(folderMeasurement, folderUri, now)) return Prerequisite.FOLDER_UNAVAILABLE
        return null
    }

    /** The privilege half of [firstMissing], unchanged from before the folder measurement existed. */
    private fun privilegeMissing(
        mode: PrivilegedMode,
        isPaired: Boolean,
        devOptionsDisabled: Boolean,
        hasSecureSettings: Boolean,
        daemonConnected: Boolean,
        shizuku: ShizukuStatus,
        canRelaunchWithoutGrant: Boolean,
        wdReadable: Boolean,
    ): Prerequisite? {
        if (mode.needsShizuku) {
            // A recorder that is already connected outranks anything Shizuku says now: the user
            // service outlives the app, so Shizuku stopping does not stop a live recording — and
            // calling that "not ready" would excuse a genuine failure as the user's fault.
            if (daemonConnected) return null
            return when (shizuku) {
                ShizukuStatus.READY -> null
                ShizukuStatus.NOT_ANSWERING -> Prerequisite.SHIZUKU_NOT_ANSWERING
                else -> Prerequisite.SHIZUKU
            }
        }

        if (!isPaired) return Prerequisite.ADB_PAIRING
        // A connected daemon outranks this flag, for the same reason it outranks Shizuku's status above
        // and the grant below: recording is flowing right now, so calling the setup incomplete would
        // excuse a genuine failure and write "this call was not recorded" against calls that were.
        if (devOptionsDisabled && !daemonConnected) return Prerequisite.DEVELOPER_OPTIONS
        // The grant is only needed to relaunch a DEAD daemon; while one is already connected, recording
        // works right now regardless of the grant, so this only counts as missing when BOTH are true.
        //
        // And only when it is the ONLY way back: the grant exists to switch Wireless debugging on. With
        // Wireless debugging already on, or an armed off-Wi-Fi listener, the recorder restarts without it —
        // A tester's OnePlus refuses the grant outright and recorded all day on the listener, while Home told
        // him after every app kill to turn Wireless debugging on, which cannot restore a refused grant.
        //
        // And only when Wireless debugging could be read (W3-G08 §5.2): an unreadable switch is no claim.
        if (!hasSecureSettings && !daemonConnected && !canRelaunchWithoutGrant && wdReadable) return Prerequisite.SECURE_SETTINGS_GRANT
        return null
    }

    /**
     * Whether a call that starts while [missing] is absent goes unrecorded. False for [Prerequisite.FOLDER_UNAVAILABLE]:
     * that call is kept inside CallVault and saved once a folder is usable (review N5), so it is not a missed call.
     */
    fun leavesCallUnrecorded(missing: Prerequisite?): Boolean =
        missing != null && missing != Prerequisite.FOLDER_UNAVAILABLE && missing != Prerequisite.SHIZUKU_NOT_ANSWERING

    /** Whether Wireless debugging could be read at all: only an on or an off is a reading. */
    fun wdReadable(state: WdState): Boolean = state == WdState.ON || state == WdState.OFF

    /** Whether the recorder can be restarted without the grant: see [firstMissing]. */
    fun canRelaunchWithoutGrant(wirelessDebuggingOn: Boolean, loopbackArmed: Boolean, adbd: AdbdState): Boolean =
        wirelessDebuggingOn || (loopbackArmed && adbd != AdbdState.STOPPED)
}

/**
 * Reports, for the status card, that the call starting at [atMillis] could not have been recorded
 * because [missing] was absent — precise reporting (naming the exact cause via
 * [SetupHealthStore.recordMissedWhileNotReady]) instead of leaving it to the gap sweep to later infer
 * an unexplained [SetupHealth.CallNotRecorded] for a call that was never recordable in the first place.
 *
 * Two refusals matter as much as the recording itself:
 *  - A no-op when [missing] is null: a daemon that dies later on an otherwise-complete setup is the
 *    normal path this whole feature exists to catch, and must stay reportable, so nothing is ever
 *    recorded here on that path.
 *  - GATED on the setup having verified at least once before ([HealthFacts.lastVerifiedAt] > 0). A user
 *    who has never had a single working call — mid-onboarding, no folder configured yet, never paired —
 *    must never be told a call was "missed"; there is nothing earlier that proved recording ever worked
 *    for them to have lost. Without this gate, reporting turns into nagging someone who never finished
 *    setting the app up.
 */
fun SetupHealthStore.recordMissedForMissingPrerequisite(missing: Prerequisite?, atMillis: Long, label: String?) {
    if (!SetupPrerequisites.leavesCallUnrecorded(missing)) return
    missing ?: return
    val facts = read()
    if (!facts.everRecorded) return
    // The check can finish after the call: a recording that finished since it began means this call recorded (BabApps #505 r3).
    if (facts.lastRecordedAt >= atMillis) return
    recordMissedWhileNotReady(atMillis, label, missing)
}
