/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.baba.callvault.utils.AppLogger

/** Wireless debugging as best it can be known: a hidden read is not an "off". */
enum class WdState {
    ON, OFF,

    /** Nothing could say: the app's read can be hidden and no recorder is alive to ask. A settled answer. */
    UNKNOWN,

    /** The shell was asked and did not answer in time (busy, hung, died). No information: change nothing and ask again. */
    NO_INFO,
}

/**
 * Which reading of Wireless debugging to believe, and whether an off is known not to be the user's (BabApps #407).
 *
 * On Android 17 QPR3 the app's own read of `adb_wifi_enabled` can be redacted: it reads 0 whatever the truth. The shell's read
 * (the recorder's `setting_adb_wifi_enabled` dump) is true. Where the app's read may be redacted, every decision that rests on
 * "it is off" (the observer, the release, the enable gate, the shutdown hook) asks the shell, and with no recorder to ask the
 * state is [WdState.UNKNOWN], never "off".
 *
 * Whether a build redacts is LEARNT, per Build.FINGERPRINT, never taken from the Android version: while a recorder is alive,
 * a shell read of "on" against an app read that is not 1 marks the build ([learnRedaction]). A build with a truthful read
 * keeps its automatic recovery without any proof.
 *
 * "Proof": on a build that may redact, an automatic switch-on needs positive evidence that the last off was Android's or ours
 * ([recordOff]), because the observer's readings may have been hidden. The proof belongs to one boot and to one watch of the
 * switch: it is dropped when the watchers start or stop and when the phone has rebooted, so it can never outlive what it saw.
 */
object WirelessDebuggingReading {


    private const val TAG = "CV:WdReading"
    private const val SETTING = "adb_wifi_enabled"
    private const val WD_DUMP = "setting_adb_wifi_enabled"
    private const val KEY_NON_USER_OFF = "wd_off_non_user"
    private const val KEY_PROOF_BOOT = "wd_off_non_user_boot"
    private const val KEY_REDACTED_FP = "redacted_fingerprint"
    private const val KEY_SHUTDOWN_PROOF_BOOT = "wd_off_shutdown_proof_boot"
    private const val KEY_WATCH_BOOT = "wd_watch_boot"
    private const val KEY_GAP_BOOT = "wd_watch_gap_boot"
    private const val KEY_LOOK_BOOT = "wd_first_look_boot"
    private const val KEY_WATCHING = "wd_watching"

    /** Pure: the state from the app's raw read (null = absent), whether it can be redacted, and the shell's read. */
    fun resolve(appRaw: Int?, redactable: Boolean, shell: Int?): WdState = when {
        appRaw == 1 -> WdState.ON
        !redactable -> WdState.OFF
        shell == 1 -> WdState.ON
        shell == 0 -> WdState.OFF
        else -> WdState.UNKNOWN
    }

    /** Pure: the shell says on and the app does not: this build hides the switch from apps. */
    fun disagreesAsRedacted(appRaw: Int?, shell: Int?): Boolean = shell == 1 && appRaw != 1

    private fun prefs(context: Context) = AdbWriteBlockStore.prefs(context)

    private fun realRaw(context: Context): Int? =
        runCatching { Settings.Global.getInt(context.contentResolver, SETTING) }.getOrNull()

    /**
     * The app's own, raw read of the switch (null = the key is absent). The ONE place the setting is read raw (WdRawReadGuardTest): a 0 here may be
     * Android 17 QPR3's redaction, so a decision that rests on "it is off" asks [state] instead. For a log line or "is it a 1", this is enough.
     */
    fun rawApp(context: Context): Int? = realRaw(context)

    /** [rawApp] with [absent] in place of a missing key (the logs print -1). */
    fun rawAppOr(context: Context, absent: Int): Int = realRaw(context) ?: absent

    /** The last answer [state] got from the shell, so a caller that must not block (a screen, a policy input) can still see through a redacted read. */
    private class Resolved(val state: WdState, val atElapsed: Long, val boot: Int)
    @Volatile private var lastResolved: Resolved? = null

    /**
     * [state] without waiting: an app read of 1 is ON, a truthful build's read is believed, and on a build that hides the switch the
     * last shell answer of this boot counts for [RESOLVED_FRESH_MS]. With none, UNKNOWN (never "off"). Safe on the main thread.
     */
    fun stateWithoutBlocking(context: Context): WdState {
        val raw = appRaw(context)
        if (raw == 1 || !mayBeRedacted(context)) return resolve(raw, mayBeRedacted(context), null)
        val r = lastResolved ?: return WdState.UNKNOWN
        val fresh = r.boot == bootCount(context) && android.os.SystemClock.elapsedRealtime() - r.atElapsed in 0..RESOLVED_FRESH_MS
        return if (fresh) r.state else WdState.UNKNOWN
    }

    /** [stateWithoutBlocking] as "proven on": what the policy inputs that cannot wait for the shell take as "Wireless debugging is on". */
    fun isOnWithoutBlocking(context: Context): Boolean = stateWithoutBlocking(context) == WdState.ON

    private const val RESOLVED_FRESH_MS = 120_000L

    /** Any change of the switch makes the remembered shell answer stale: the next non-blocking read must not use it. */
    fun forgetResolved() { lastResolved = null }

    private const val KEY_ALIVE_WALL = "wd_watch_alive_wall"
    private const val KEY_ALIVE_BOOT = "wd_watch_alive_boot"

    /** How often the keep-alive tick may write its "the watch is alive" mark: a write per tick would be a disk write a minute for nothing. */
    const val ALIVE_EVERY_MS = 5 * 60 * 1000L

    /**
     * The watch of the switch is alive now (called from the keep-alive tick, off the main thread). Kept with commit() every [ALIVE_EVERY_MS] at most: after a reboot with
     * no shutdown record (a crash, a pulled battery) the gap between this mark and the reboot is the only unwatched stretch in which the user could have switched it off.
     */
    fun noteWatchAlive(context: Context, wallMs: Long = System.currentTimeMillis()) {
        val p = prefs(context)
        val last = p.getLong(KEY_ALIVE_WALL, 0L)
        if (last != 0L && wallMs - last in 0 until ALIVE_EVERY_MS && p.getInt(KEY_ALIVE_BOOT, Int.MIN_VALUE) == bootCount(context)) return
        p.edit().putLong(KEY_ALIVE_WALL, wallMs).putInt(KEY_ALIVE_BOOT, bootCount(context)).commit()
        runCatching { WdWatchIntervals.mark(context, wallMs) } // the interval the app's watch was running in (BabApps #454)
    }

    /** The last "the watch is alive" mark (wall time, boot count), or null when none was ever written. */
    fun lastWatchAlive(context: Context): Pair<Long, Int>? {
        val p = prefs(context)
        val wall = p.getLong(KEY_ALIVE_WALL, 0L).takeIf { it != 0L } ?: return null
        return wall to p.getInt(KEY_ALIVE_BOOT, Int.MIN_VALUE)
    }

    /** True while the watch of the switch is running (set when it registers, cleared when it stops cleanly): what a shutdown record may rely on. */
    fun isWatching(context: Context): Boolean = prefs(context).getBoolean(KEY_WATCHING, false)

    /** The app's read as the app sees it: the debug fault redacts it as QPR3 does. */
    private fun appRaw(context: Context): Int? = if (AdbSettingsFault.isInjected(context)) 0 else realRaw(context)

    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    fun isRedactedBuild(context: Context, fingerprint: String = Build.FINGERPRINT): Boolean =
        prefs(context).getString(KEY_REDACTED_FP, null) == fingerprint

    private val learnLock = Any()

    /** Remembers the build as hiding the switch. True only for the call that learnt it: two threads learning at once say it once. */
    fun markRedacted(context: Context, fingerprint: String = Build.FINGERPRINT): Boolean = synchronized(learnLock) {
        if (isRedactedBuild(context, fingerprint)) return false
        prefs(context).edit().putString(KEY_REDACTED_FP, fingerprint).commit()
        true
    }

    /** Debug receiver only (A17_FORGET): forgets the learnt "this build hides the switch" and the proof that rests on it, so a run starts from unknown. */
    internal fun forgetLearntForDebug(context: Context) {
        prefs(context).edit().remove(KEY_REDACTED_FP).remove(KEY_NON_USER_OFF).remove(KEY_PROOF_BOOT).commit()
    }

    /** True when the app's read cannot be trusted as an "off": a debug fault, an absent key, or a build learnt as redacting. */
    fun mayBeRedacted(context: Context): Boolean =
        AdbSettingsFault.isInjected(context) || realRaw(context) == null || isRedactedBuild(context)

    /** While a recorder is alive: compare the two reads, and remember a build whose app read hides an on switch. Blocking; off the main thread. */
    fun learnRedaction(context: Context) {
        if (isRedactedBuild(context)) return
        val shell = (AdbSettingsWriter.readShell(WD_DUMP) as? ShellRead.Value)?.value ?: return
        if (disagreesAsRedacted(appRaw(context), shell)) {
            if (!markRedacted(context)) return // another thread learnt it a moment ago and said so
            val line = "this build of Android hides Wireless debugging from the app (the shell reads $shell, the app reads ${appRaw(context)}); " +
                "remembered for build ${Build.FINGERPRINT}; automatic switch-ons now need proof that the last off was not the user's"
            AppLogger.i(TAG, line)
            runCatching { TransportTimeline.event(context, line) }
        }
    }

    /** Blocking (it may ask the shell): never on the main thread. */
    fun state(context: Context): WdState {
        val raw = appRaw(context)
        val redactable = mayBeRedacted(context)
        if (raw == 1 || !redactable) return resolve(raw, redactable, null)
        return when (val read = AdbSettingsWriter.readShell(WD_DUMP)) {
            is ShellRead.Value -> resolve(raw, true, read.value).also {
                lastResolved = Resolved(it, android.os.SystemClock.elapsedRealtime(), bootCount(context))
            }
            ShellRead.NoRecorder, ShellRead.Unreadable -> WdState.UNKNOWN
            ShellRead.NoInfo -> WdState.NO_INFO
        }
    }

    /** [state], asking again after a pause while the answer is no information. Blocking. */
    fun stateWithRetry(context: Context, attempts: Int, pauseMs: Long): WdState {
        var state = state(context)
        var left = attempts - 1
        while (state == WdState.NO_INFO && left-- > 0) {
            try { Thread.sleep(pauseMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return state }
            state = state(context)
        }
        return state
    }

    /** True when an automatic switch-on has what it needs: a read that cannot lie, or proof (this boot, this watch) that the last off was not the user's. */
    fun userStateProven(context: Context): Boolean {
        if (!mayBeRedacted(context)) return true
        val p = prefs(context)
        val boot = bootCount(context)
        return (p.getBoolean(KEY_NON_USER_OFF, false) && p.getInt(KEY_PROOF_BOOT, Int.MIN_VALUE) == boot) ||
            // No timer: the proof dies on any change seen or unreadable, a watch gap or a watch stop. A phone with no boot_count
            // (-1) gets no shutdown proof at all: a boot cannot be told apart, so it fails safe.
            (boot >= 0 && p.getInt(KEY_SHUTDOWN_PROOF_BOOT, Int.MIN_VALUE) == boot)
    }

    /**
     * The first look after a boot found the switch off while it was on at shutdown, with no user event in between (BabApps #408):
     * the phone switched it off while shutting down. Stamped with this boot, and separate from [recordOff] so the watch that
     * starts a moment later does not wipe it; any later change the observer sees ([recordOff]) or a stop of the watch replaces it.
     */
    fun recordShutdownProof(context: Context) {
        prefs(context).edit().putInt(KEY_SHUTDOWN_PROOF_BOOT, bootCount(context))
            .commit()
    }

    /**
     * The first look after a boot may take a proof only if nothing was seen to happen to the switch since boot: the watch has
     * run in this boot, did not lose time (a gap), and no off or change has been recorded. Otherwise the user may have acted
     * unseen (BabApps #408 review).
     */
    fun shutdownProofAllowed(context: Context): Boolean {
        val p = prefs(context)
        val boot = bootCount(context)
        return boot >= 0 && p.getInt(KEY_WATCH_BOOT, Int.MIN_VALUE) == boot && p.getInt(KEY_GAP_BOOT, Int.MIN_VALUE) != boot &&
            p.getInt(KEY_PROOF_BOOT, Int.MIN_VALUE) != boot
    }

    fun watchStartedThisBoot(context: Context): Boolean = prefs(context).getInt(KEY_WATCH_BOOT, Int.MIN_VALUE) == bootCount(context)

    /** True when the first look after this boot has already decided. Written with commit(): a second look must not undo it. */
    fun firstLookDone(context: Context): Boolean = prefs(context).getInt(KEY_LOOK_BOOT, Int.MIN_VALUE) == bootCount(context)

    fun markFirstLookDone(context: Context) {
        prefs(context).edit().putInt(KEY_LOOK_BOOT, bootCount(context)).commit()
    }

    internal fun forgetShutdownProofForDebug(context: Context) {
        prefs(context).edit().remove(KEY_SHUTDOWN_PROOF_BOOT).remove(KEY_LOOK_BOOT).remove(KEY_GAP_BOOT).remove(KEY_WATCH_BOOT).commit()
    }

    /** Written with commit() (it decides whether a switch may be turned on after a process kill): off the main thread. */
    fun recordOff(context: Context, nonUser: Boolean) {
        // Anything the observer saw supersedes the proof taken from the first look after boot.
        prefs(context).edit().putBoolean(KEY_NON_USER_OFF, nonUser).putInt(KEY_PROOF_BOOT, bootCount(context)).remove(KEY_SHUTDOWN_PROOF_BOOT).commit()
    }

    /** The last registration found the earlier watch of THIS boot ended without a stop (the process died and restarted): a gap in the same boot. In memory. */
    @Volatile var lastRegistrationGapThisBoot: Boolean = false
        private set

    /**
     * The watchers have started. Returns true when the earlier watch never stopped cleanly (the process died): a gap in
     * what was seen, logged. The proof always starts empty. Off the main thread.
     */
    fun onWatchersRegistered(context: Context): Boolean {
        val p = prefs(context)
        val gap = p.getBoolean(KEY_WATCHING, false)
        val boot = bootCount(context)
        // A "watching" flag left over from before a reboot is no gap in this boot; one from this boot is: time went unwatched.
        val gapThisBoot = gap && p.getInt(KEY_WATCH_BOOT, Int.MIN_VALUE) == boot
        lastRegistrationGapThisBoot = gapThisBoot
        val edit = p.edit().putBoolean(KEY_WATCHING, true).putBoolean(KEY_NON_USER_OFF, false).putInt(KEY_WATCH_BOOT, boot)
        // A proof taken before an unwatched stretch cannot vouch for it.
        if (gapThisBoot) edit.putInt(KEY_GAP_BOOT, boot).remove(KEY_SHUTDOWN_PROOF_BOOT)
        edit.commit()
        runCatching { WdWatchIntervals.start(context) }
        if (gap) JoinToggleMarker(context).noteWatchGap() // changes in the gap were not seen
        // The last value the ledger holds cannot be vouched for across a gap: the baseline read that follows makes it known again.
        if (gap) runCatching { WdLedger.of(context).markValueUnknown() }
        if (gap) {
            val line = "Wireless debugging watch: the earlier watch ended without a stop (the process died); changes in the gap were not seen, so no off is proven to be Android's"
            AppLogger.i(TAG, line)
            runCatching { TransportTimeline.event(context, line) }
        }
        return gap
    }

    fun onWatchersUnregistered(context: Context) {
        JoinToggleMarker(context).noteWatchGap() // from here nothing is watched
        runCatching { WdWatchIntervals.end(context) }
        prefs(context).edit().putBoolean(KEY_WATCHING, false).putBoolean(KEY_NON_USER_OFF, false).remove(KEY_SHUTDOWN_PROOF_BOOT).commit()
    }

    /**
     * A change of the switch that nothing could read (a settled [WdState.UNKNOWN]). If we wrote it a moment ago it is our own
     * off and proves itself; otherwise nothing accounts for it and the proof is dropped.
     */
    fun onUnreadableChange(context: Context) {
        val ours = AdbShell.didWeJustSetWirelessDebugging(enabled = false) || AdbShell.isOwnJoinToggleInFlight(context)
        recordOff(context, nonUser = ours)
        // Our own off is a known 0; any other unreadable change leaves the ledger's value, and its ownership, unvouched for (BabApps #434).
        runCatching {
            val ledger = WdLedger.of(context)
            when {
                ours -> ledger.recordChange(0, WdActor.OURS, "our own off, not readable")
                AdbShell.didWeJustSetWirelessDebugging(enabled = true) -> ledger.recordChange(1, WdActor.OURS, "our own on, not readable")
                else -> ledger.markValueUnknown()
            }
        }
        // A change nothing could read, not ours (neither of our two recent writes): a join toggle waiting on an unreadable switch learns the user may have acted.
        if (!ours && !AdbShell.didWeJustSetWirelessDebugging(enabled = true)) JoinToggleMarker(context).noteChangeSeen()
        runCatching {
            TransportTimeline.event(context, if (ours) "Wireless debugging changed and could not be read; it is our own switch-off (written a moment ago)" else "Wireless debugging changed and could not be read; no automatic switch-on until an off is accounted for")
        }
    }

    /**
     * A change that could not be read after every retry: a settled "unknown" and a "no answer" that stayed one are treated the
     * same, so the proof survives only when the change is our own off. A real answer is not handled here.
     */
    fun onChangeWithoutReading(context: Context, state: WdState) {
        if (state == WdState.UNKNOWN || state == WdState.NO_INFO) onUnreadableChange(context)
    }

    /** Only Android's or our own doing proves an off is not the user's. A reverted "on" leaves the user's earlier off in force and proves nothing. */
    fun isProofOfNonUserOff(cause: WirelessDebuggingOffCause): Boolean = when (cause) {
        WirelessDebuggingOffCause.OURS,
        WirelessDebuggingOffCause.ANDROID_REFUSED,
        WirelessDebuggingOffCause.ANDROID_NO_WIFI,
        WirelessDebuggingOffCause.ANDROID_NETWORK_CHANGED,
        WirelessDebuggingOffCause.ANDROID_AUTO_BLOCKER,
        WirelessDebuggingOffCause.ANDROID_SHUTDOWN,
        WirelessDebuggingOffCause.THIRD_PARTY,
        WirelessDebuggingOffCause.AFTER_OUR_ADBD_RESTART,
        // #463: the phone's unlock revert of OUR on, after the user probe found nobody at Settings: the re-apply may put it back.
        WirelessDebuggingOffCause.OEM_UNLOCK_REVERT -> true
        else -> false
    }

    fun isProofOfNonUserOff(verdict: WirelessDebuggingSettledVerdict): Boolean = verdict != WirelessDebuggingSettledVerdict.USER
}
