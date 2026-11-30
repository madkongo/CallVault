/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import android.content.BroadcastReceiver
import com.baba.callvault.server.WirelessDebuggingApproval
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.WdWatchRecord
import com.baba.callvault.data.ModeCapability
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.WdLines

/**
 * What the shutdown hook saw and did, kept across the reboot so the first recorder after boot can say what became of it.
 * This is also the evidence BabApps #408 (what the phone does to Wireless debugging at shutdown) needs.
 */
data class ShutdownWdRecord(
    val bootCount: Int,
    val atMs: Long,
    /** The shell's read of Wireless debugging just before we acted; null when unreadable. */
    val before: Int?,
    val decision: String,
    /** The shell's read right after our write; null when we wrote nothing or could not read. */
    val after: Int?,
) {
    companion object {
        private const val KEY_BOOT = "sd_boot_count"
        private const val KEY_AT = "sd_at"
        private const val KEY_BEFORE = "sd_before"
        private const val KEY_DECISION = "sd_decision"
        private const val KEY_AFTER = "sd_after"
        private const val ABSENT = -2

        /** The saved decision of a shutdown at which CallVault really wrote the switch on. */
        const val DECISION_SWITCHED_ON = "SWITCH_ON"
        const val DECISION_NOT_WRITTEN = "SWITCH_ON_NOT_WRITTEN"

        /** One line for the always-on file, or null while no reboot has happened since the record. */
        fun afterBootLine(record: ShutdownWdRecord, bootCountNow: Int, wdNow: Int?, ownOnWriteAtMs: Long? = null): SafeLine? {
            if (bootCountNow <= record.bootCount) return null
            // What the phone kept through the reboot is only what is read before CallVault's own first switch-on after boot.
            val now = if (ownOnWriteAtMs != null) {
                Arg.line(SafeLine.of(WdLines.WD_SD_NOW_TRIED, read(wdNow), WdWords.stamp(ownOnWriteAtMs)))
            } else read(wdNow)
            // "unreadable" only for a write that was made; nothing written says so.
            val after = if (record.decision == DECISION_SWITCHED_ON) Arg.line(SafeLine.of(WdLines.WD_SD_AFTER_WRITE, read(record.after)))
            else WdWords.word(WdLines.WD_NO_WRITE)
            return SafeLine.of(WdLines.WD_SD_AFTER_BOOT, now, WdWords.stamp(record.atMs), read(record.before), WdWords.decision(record.decision), after)
        }

        private fun read(value: Int?): Arg = AdbWords.readOrUnreadable(value)

        /** Written with commit(): the shutdown is exactly when the process is killed. */
        fun save(context: Context, record: ShutdownWdRecord) {
            AdbWriteBlockStore.prefs(context).edit()
                .putInt(KEY_BOOT, record.bootCount).putLong(KEY_AT, record.atMs)
                .putInt(KEY_BEFORE, record.before ?: ABSENT).putString(KEY_DECISION, record.decision)
                .putInt(KEY_AFTER, record.after ?: ABSENT).commit()
        }

        fun load(context: Context): ShutdownWdRecord? {
            val p = AdbWriteBlockStore.prefs(context)
            val decision = p.getString(KEY_DECISION, null) ?: return null
            return ShutdownWdRecord(
                bootCount = p.getInt(KEY_BOOT, -1),
                atMs = p.getLong(KEY_AT, 0L),
                before = p.getInt(KEY_BEFORE, ABSENT).takeIf { it != ABSENT },
                decision = decision,
                after = p.getInt(KEY_AFTER, ABSENT).takeIf { it != ABSENT },
            )
        }

        fun clear(context: Context) {
            AdbWriteBlockStore.prefs(context).edit()
                .remove(KEY_BOOT).remove(KEY_AT).remove(KEY_BEFORE).remove(KEY_DECISION).remove(KEY_AFTER).commit()
        }
    }
}

/**
 * The shutdown hook: asks the live recorder to switch Wireless debugging on, where the existing rules already allow
 * CallVault to switch it on (owner decision 4, BabApps #407).
 */
object ShutdownWdHook {

    private const val TAG = "CV:ShutdownWd"
    private const val READ_KEY = "setting_adb_wifi_enabled"

    /** The shell's read of Wireless debugging (the app's own read is hidden on these builds), or null. Bounded, one in flight. */
    internal fun readWdAsShell(): Int? = AdbSettingsWriter.readAsShell(READ_KEY)

    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    /**
     * Blocking: a binder read, the write, a binder read. The caller bounds it. [wifi] is a seam only so a unit test can
     * stand on Wi-Fi; the real one looks at the phone.
     */
    fun run(context: Context, wifi: () -> WifiState = { WifiState.of(context) }): ShutdownWdDecision {
        val app = context.applicationContext
        val prefs = AppPreferences(app)
        val recorder = RecorderConnection.service?.takeIf { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) }
        val modeAllows = ModeCapability.WIRELESS_DEBUGGING_CONTROL.isAvailable(prefs.getPrivilegedMode(), Build.VERSION.SDK_INT)
        val recordingOn = prefs.getRecordingState().isRecordingAllowed
        // Any doubt about a call reads as "a call": a shutdown is no reason to touch a recording.
        val call = runCatching { CallInProgressGate.isCallInProgress(app) }.getOrDefault(true)
        val before = if (recorder != null && modeAllows) readWdAsShell() else null
        val gate = WirelessDebuggingEnableGate.decide(
            alreadyOn = before == 1,
            hasGrant = true, // the shell writes; the app's own grant is not what is needed here
            wifi = wifi(),
            userTurnedOff = prefs.wasWirelessDebuggingTurnedOffByUser() || AdbShell.userOffPending.isPending(),
            enforced = prefs.isWirelessDebuggingEnforced(),
        )
        // Only where the app cannot write by itself: a phone where it can has the keep-alive to switch it on after boot.
        val appCanWrite = AdbSettingsWriter.appWriteState(app) == AppWriteState.WORKS
        val decision = ShutdownWdPolicy.decide(
            modeAllows, recordingOn, recorder != null, call, before, gate,
            appCanWrite = appCanWrite, userStateProven = WirelessDebuggingReading.userStateProven(app),
        )
        var after: Int? = null
        var wrote = SafeLine.of(WdLines.WD_NO_WRITE)
        var maybeWritten = false
        // Round 2 (M2): Auto Blocker turns both switches off at any change; the shutdown write is skipped and said.
        val autoBlocked = decision == ShutdownWdDecision.SWITCH_ON && runCatching { AutoBlocker.isBlocking(app) }.getOrDefault(true)
        if (autoBlocked) wrote = SafeLine.of(WdLines.WD_NO_WRITE_AUTO_BLOCKER)
        if (decision == ShutdownWdDecision.SWITCH_ON && !autoBlocked) {
            AdbShell.markOwnWirelessDebuggingWrite(1)
            val result = AdbSettingsWriter.write(app, AdbSettingsWriter.WD, "1")
            wrote = SafeLine.of(
                WdLines.WD_WROTE, Arg.code(result.outcome),
                result.route?.let { Arg.line(SafeLine.of(AdbLines.ASW_VIA, AdbWords.word(WdWords.route(it)))) } ?: AdbWords.word(AdbLines.WORD_EMPTY),
            )
            maybeWritten = result.written || result.ambiguous // an ambiguous answer may have been a real write
            if (result.written) {
                AdbShell.recordOurEnable(app, prefs, borrowing = false)
                after = readWdAsShell()
            } else {
                AdbShell.unmarkOwnWirelessDebuggingWrite(1) // nothing was written: the user's next change must not look like ours
            }
        }
        val line: SafeLine = SafeLine.of(
            WdLines.WD_SD_RUN, AdbWords.readOrUnreadable(before), Arg.code(decision), Arg.line(wrote),
            if (after == null) WdWords.word(WdLines.WD_NOT_READ) else Arg.status(after),
        )
        AppLogger.i(TAG, line.render())
        runCatching { TransportTimeline.event(app, line) }
        // With no recorder the switch cannot be read, and the first look after the boot would have no record to compare with (BabApps #434,
        // N2-033): the ledger's last value of THIS boot stands in for it. The watch has seen every change since, or a gap says it did not.
        // Only while the watch was running and the ledger still vouches for the value (no unreadable change, no watch gap, no stay in another mode).
        val recordedBefore = before ?: WdLedger.of(app).lastKnownValueThisBoot()?.takeIf { WirelessDebuggingReading.isWatching(app) }
        if (recordedBefore != null) {
            // A switch-on that was refused wrote nothing: saved as such, so the line after the reboot says "no write".
            val saved = if (decision == ShutdownWdDecision.SWITCH_ON && !maybeWritten) ShutdownWdRecord.DECISION_NOT_WRITTEN else decision.name
            ShutdownWdRecord.save(app, ShutdownWdRecord(bootCount(app), System.currentTimeMillis(), recordedBefore, saved, after))
            if (before == null) runCatching { TransportTimeline.event(app, SafeLine.of(WdLines.WD_SD_NO_RECORDER)) }
        }
        return decision
    }

    /**
     * The first look after the boot (BabApps #408). Wireless debugging on at shutdown and off now, with nothing seen to happen
     * to the switch in between, is the phone switching it off while shutting down: that is Android's, so it is not held off as
     * the user's, and the restore rules may switch it on again where they already may.
     *
     * "Nothing seen" is checked, not assumed ([WirelessDebuggingReading.shutdownProofAllowed]): the watch has run this boot with
     * no gap and has recorded no change, and the user's flag is not set. An off that was already there at shutdown, or any sign
     * of the user, proves nothing. Decided once per boot. Logged always-on, with the reason.
     */
    internal fun noteOffAtShutdown(app: Context, record: ShutdownWdRecord, wdNow: Int?) {
        synchronized(firstLookLock) { noteOffLocked(app, record, wdNow) }
    }

    /** The two entry points (the watch thread and the recorder-up path) meet here: check, decide and mark are one step under this lock. */
    private val firstLookLock = Any()

    private fun noteOffLocked(app: Context, record: ShutdownWdRecord, wdNow: Int?) {
        if (wdNow == null || WirelessDebuggingReading.firstLookDone(app)) return
        // The watch's own first look is the one that can vouch for "nothing happened"; before it starts there is nothing to vouch with.
        if (!WirelessDebuggingReading.watchStartedThisBoot(app)) return
        val wasOn = record.before == 1 || (record.decision == ShutdownWdRecord.DECISION_SWITCHED_ON && record.after == 1)
        val userEvent = AppPreferences(app).wasWirelessDebuggingTurnedOffByUser() || AdbShell.userOffPending.isPending()
        val unseen = !WirelessDebuggingReading.shutdownProofAllowed(app)
        val proven = wdNow == 0 && wasOn && !userEvent && !unseen
        if (proven) WirelessDebuggingReading.recordShutdownProof(app)
        WirelessDebuggingReading.markFirstLookDone(app)
        if (wdNow == 0 || userEvent) {
            val why = when {
                proven -> SafeLine.of(WdLines.WD_SD_WHY_PROVEN)
                userEvent -> SafeLine.of(WdLines.WD_SD_WHY_USER_EVENT)
                !wasOn -> SafeLine.of(WdLines.WD_SD_WHY_NOT_ON, AdbWords.readOrUnreadable(record.before))
                unseen -> SafeLine.of(WdLines.WD_SD_WHY_UNSEEN)
                else -> SafeLine.of(WdLines.WD_SD_WHY_NONE)
            }
            val line: SafeLine = SafeLine.of(WdLines.WD_SD_DECISION, WdWords.word(if (proven) WdLines.WD_SD_ANDROID_SHUTDOWN else WdLines.WD_SD_NOT_PROVEN), Arg.line(why))
            AppLogger.i(TAG, line.render())
            runCatching { TransportTimeline.event(app, line) }
            // On at shutdown, off now, and not proven to be the phone's: the user may have acted unseen, so they are asked (nothing is written).
            if (wdNow == 0 && wasOn && !proven && !userEvent) askBecauseUnexplainedOff(app, SafeLine.of(WdLines.WHY_SD_ON_OFF_UNKNOWN))
        }
    }

    /**
     * The first look through the watch's own read ([WirelessDebuggingReading.stateWithRetry]), with NO recorder needed: on a phone
     * where Wireless debugging is the only transport and the phone switched it off at shutdown, no recorder comes up after the
     * boot, so the proof must come from the app's own read where that read is trustworthy. On a build that redacts the app's
     * read and with no recorder the state is UNKNOWN: logged, no proof.
     */
    fun firstLookAfterBoot(context: Context, state: WdState) {
        val app = context.applicationContext
        val record = ShutdownWdRecord.load(app) ?: run { decideOffWithNoRecord(app, state); return }
        if (!rebootedSince(app, record) || WirelessDebuggingReading.firstLookDone(app)) return
        when (state) {
            WdState.ON -> { WdWaiting.set(app, false); synchronized(firstLookLock) { WirelessDebuggingReading.markFirstLookDone(app) } } // nothing to prove, and a later off is not the shutdown's
            WdState.OFF -> noteOffAtShutdown(app, record, 0)
            WdState.UNKNOWN, WdState.NO_INFO -> {
                val line: SafeLine = SafeLine.of(WdLines.WD_SD_UNREADABLE_FIRST_LOOK, Arg.code(state))
                AppLogger.i(TAG, line.render())
                runCatching { TransportTimeline.event(app, line) }
            }
        }
    }

    /**
     * 📐 Platform fact (AOSP android15-release, read from source, not measured here): at boot Android itself sets the switch back to off. AdbService.systemReady()
     * (AdbService.java:258-281) writes ADB_WIFI_ENABLED from the persistent property persist.adb.tls_server.enable, then AdbService.bootCompleted() (:289-294) calls
     * setAdbEnabled(true, WIFI), which reaches AdbDebuggingManager's MSG_ADBDWIFI_ENABLE (AdbDebuggingManager.java:1067): with no trusted Wi-Fi connected yet,
     * getCurrentWifiApInfo() is null and the handler writes ADB_WIFI_ENABLED = 0 (:1073-1076). So an off found at boot is Android's, unless the user had it off before.
     *
     * No shutdown record (a crash, a pulled battery, a forced reboot): the off is still Android's boot reset when the ledger vouches that it was ON and the watch was
     * alive within [HEARTBEAT_GAP_MS] before the reboot (the keep-alive tick marks "alive" every 5 min, so 10 min is two marks): the user had no unwatched stretch long enough
     * to switch it off unseen. Only a real gap (no mark, an older mark, a value the ledger does not vouch for) is asked about. The branch that decided is logged.
     */
    private fun decideOffWithNoRecord(app: Context, state: WdState) {
        if (state == WdState.ON) WdWaiting.set(app, false) // it is on: nothing is waiting to be explained
        if (state != WdState.OFF || WirelessDebuggingReading.firstLookDone(app) || !WirelessDebuggingReading.watchStartedThisBoot(app)) return
        val ledger = WdLedger.of(app)
        val last = ledger.lastChange ?: return
        if (last.value != 1 || last.bootCount == bootCount(app) || bootCount(app) < 0) return
        decideFromRecords(app)
    }

    /**
     * Called at every keep-alive tick while the decision is WAITING: the recorder's records may be readable now. The gate that started the wait (the ledger's last value was ON
     * in an earlier boot) was already passed and is not asked again, because later changes in this boot would otherwise leave the wait with no way out.
     */
    fun retryWaiting(context: Context, state: WdState) {
        val app = context.applicationContext
        if (!WdWaiting.isWaiting(app)) return
        if (state == WdState.ON) { WdWaiting.set(app, false); return }
        if (state != WdState.OFF || WirelessDebuggingReading.firstLookDone(app)) return
        decideFromRecords(app)
    }

    private fun decideFromRecords(app: Context) {
        // The recorder's own records, which outlive the app and the reboot (BabApps #454). Nothing readable (no recorder up, the copy unreadable): WAIT, and hold every write
        // (WdWaiting is read by the enable gate) until they can decide; no question either.
        val fetched = WdDaemonRecords.readAll(app) ?: run {
            WdWaiting.set(app, true)
            if ((WdWaiting.waitedMs(app) ?: 0L) >= WdWaiting.BOUND_MS) {
                // Never held silently: the user is told and asked, and "turn it back on" works with no recorder (the app writes the switch itself).
                WdWaiting.set(app, false)
                synchronized(firstLookLock) { WirelessDebuggingReading.markFirstLookDone(app) }
                val line: SafeLine = SafeLine.of(WdLines.WD_SD_ASKED_UNREADABLE, WdWords.minutes(WdWaiting.BOUND_MS))
                AppLogger.i(TAG, line.render())
                runCatching { TransportTimeline.event(app, line) }
                askBecauseUnexplainedOff(app, SafeLine.of(WdLines.WHY_SD_NO_EXPLAIN, WdWords.minutes(WdWaiting.BOUND_MS)))
                return
            }
            val line: SafeLine = SafeLine.of(WdLines.WD_SD_WAITING, WdWords.minutes(WdWaiting.BOUND_MS))
            AppLogger.i(TAG, line.render())
            runCatching { TransportTimeline.event(app, line) }
            return
        }
        WdWaiting.set(app, false)
        synchronized(firstLookLock) { WirelessDebuggingReading.markFirstLookDone(app) }
        // The newest record of an earlier boot that is not a shutdown-time one (the #408 off at shutdown is never "the last record before the reboot").
        val before = fetched.records.filter { it.boot != bootCount(app) && !it.shutdown }.maxByOrNull { it.seq }
        // The same checks as the shutdown-record path: no user event on record, and nothing seen this boot that could have been the user.
        val userEvent = AppPreferences(app).wasWirelessDebuggingTurnedOffByUser() || AdbShell.userOffPending.isPending()
        // Boot start = now minus the time since boot; the proof is the newest record's WALL time to that boot start, two minutes at most: a long window cannot vouch for an off
        // whose cause (the user's tap) may itself have killed the recorder before it recorded.
        val bootStartWall = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val ageMs = before?.let { bootStartWall - it.wallAt }
        val appMark = WirelessDebuggingReading.lastWatchAlive(app)?.let { bootStartWall - it.first }
        val newestIsUsable = before != null && before.kind != WdWatchRecord.Kind.BREAK && before.value == 1
        if (newestIsUsable && !userEvent && WirelessDebuggingReading.shutdownProofAllowed(app) && ageMs != null && ageMs in 0..WdDaemonRecords.REBOOT_PROOF_MS) {
            WirelessDebuggingReading.recordShutdownProof(app)
            val line: SafeLine = SafeLine.of(
                WdLines.WD_SD_BOOT_RESET, WdWords.minutes(WdDaemonRecords.REBOOT_PROOF_MS),
                appMark?.let { Arg.line(SafeLine.of(WdLines.WD_MIN, WdWords.minutes(it))) } ?: WdWords.word(AdbLines.WORD_ABSENT),
            )
            AppLogger.i(TAG, line.render())
            runCatching { TransportTimeline.event(app, line) }
        } else {
            val line: SafeLine = SafeLine.of(WdLines.WD_SD_ASKED_GAP, WdWords.minutes(WdDaemonRecords.REBOOT_PROOF_MS))
            AppLogger.i(TAG, line.render())
            runCatching { TransportTimeline.event(app, line) }
            askBecauseUnexplainedOff(app, SafeLine.of(WdLines.WHY_SD_GAP))
        }
    }

    /** An off found after a process restart in the same boot, with the ledger's last value ON: asked about at once. Nothing is written. */
    internal fun askForGapOff(app: Context, why: SafeLine) {
        // Our own release, whose OFF the observer never recorded because the process died first: the restored write marks and the durable own-write log say so (kotlin L4).
        if (runCatching { WdLedger.of(app).isOwnRecent(0) || WdOwnWriteLog.near(app, System.currentTimeMillis(), 0) }.getOrDefault(false)) {
            runCatching { TransportTimeline.event(app, SafeLine.of(WdLines.WD_SD_OWN_OFF)) }
            return
        }
        val line: SafeLine = SafeLine.of(WdLines.WD_SD_UNEXPLAINED, Arg.line(why))
        AppLogger.i(TAG, line.render())
        runCatching { TransportTimeline.event(app, line) }
        askBecauseUnexplainedOff(app, why)
    }

    /** An off nothing explains: the user is asked and nothing is written. Only a wish that is "none" or "wants it on" moves; what the user already said stays. */
    private fun askBecauseUnexplainedOff(app: Context, why: SafeLine) {
        val ledger = WdLedger.of(app)
        if (ledger.setWishIf(UserWdWish.NONE, UserWdWish.ASKING, why) || ledger.setWishIf(UserWdWish.WANTS_ON, UserWdWish.ASKING, why)) {
            WdAsking.askOnce(app, ledger, nobodyKnows = true)
        }
    }

    private fun rebootedSince(app: Context, record: ShutdownWdRecord): Boolean {
        val count = bootCount(app)
        // A phone that does not keep boot_count: an uptime shorter than the time since the record means it restarted.
        return if (record.bootCount >= 0 && count >= 0) count > record.bootCount
        else SystemClock.elapsedRealtime() < System.currentTimeMillis() - record.atMs
    }

    /**
     * After a reboot, once a recorder is up: logs what the phone made of the switch, against what was saved at shutdown.
     * Returns the line, or null when there is nothing to say (no record, or no reboot since).
     */
    fun reportAfterBoot(context: Context, readWd: () -> Int? = ::readWdAsShell): SafeLine? {
        val app = context.applicationContext
        val record = ShutdownWdRecord.load(app) ?: return null
        if (!rebootedSince(app, record)) return null
        val wdNow = readWd()
        noteOffAtShutdown(app, record, wdNow)
        // Asked after the read: a write that began during the read is reported too (the safe side).
        val line: SafeLine = ShutdownWdRecord.afterBootLine(record, bootCountNow = record.bootCount + 1, wdNow = wdNow, ownOnWriteAtMs = AdbShell.firstOwnOnWriteAtMs()) ?: return null
        runCatching { TransportTimeline.event(app, line) }
        // Kept while the watch has not started this boot: the first look through the watch's own read still needs the record.
        if (WirelessDebuggingReading.watchStartedThisBoot(app) || WirelessDebuggingReading.firstLookDone(app)) ShutdownWdRecord.clear(app)
        return line
    }
}

/**
 * Hears ACTION_SHUTDOWN and runs [ShutdownWdHook]. Registered in code by the keep-alive service: ShutdownThread sends the
 * broadcast with FLAG_RECEIVER_REGISTERED_ONLY, so a receiver declared in the manifest never hears it. The hook runs on its
 * own thread and is waited for only briefly; ShutdownThread waits for receivers, but not for long.
 */
class ShutdownWdReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_SHUTDOWN) return
        val app = context.applicationContext
        // First, before anything that can take time: from here an off of Wireless debugging is the phone shutting down, not the
        // user (BabApps #408). Durable, because the process is killed soon after and the observer's settle step may not get to run.
        ShutdownWindow.open(app)
        // The reading starts first, on its own thread, and is NOT waited for before the hook: the hook is the call-path-relevant
        // record (BabApps #408), so a slow commit never delays it. The reading is joined after the hook, for what is left of one budget.
        val reading = startShutdownReading(app)
        // Bounded: ShutdownThread waits for receivers, but not for long.
        val decision = (BoundedCall.run(
            BoundedName.SHUTDOWN_WD, BUDGET_MS,
            log = { runCatching { TransportTimeline.event(app, it) } },
        ) { ShutdownWdHook.run(app) } as? BoundedResult.Done)?.value
        if (decision == null) {
            AppLogger.w(TAG, "The shutdown hook did not finish in ${BUDGET_MS} ms; leaving it")
            runCatching { TransportTimeline.event(app, SafeLine.of(WdLines.WD_SD_HOOK_UNFINISHED, Arg.ms(BUDGET_MS))) }
        }
        reading.joinWithin(app)
    }

    private fun timelineEvent(app: Context, line: SafeLine) {
        runCatching { TransportTimeline.event(app, line) }
    }

    /** A shutdown reading in flight: the budget starts at [startedNs] and is shared with the hook that ran meanwhile. */
    private class ReadingInFlight(private val done: java.util.concurrent.CountDownLatch, private val startedNs: Long) {
        fun joinWithin(@Suppress("UNUSED_PARAMETER") app: Context) {
            val leftMs = readingBudgetMs - (System.nanoTime() - startedNs) / NS_PER_MS
            if (leftMs > 0) {
                try { done.await(leftMs, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        }
    }

    /**
     * The shutdown reading of the gap sweep's clock evidence (G12-A2, design W3-G12 §3.2): the wall and elapsed clocks at the moment
     * the phone says it is going down, COMMITTED before the power goes (a bounded call on its own short-lived thread, so the main
     * thread never does the write; it waits at most [READING_BUDGET_MS]). The reading says the boot ended cleanly.
     */
    private fun startShutdownReading(app: Context): ReadingInFlight {
        val done = java.util.concurrent.CountDownLatch(1)
        val startedNs = System.nanoTime()
        val wall = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val cachedBoot = com.baba.callvault.system.storage.repair.CaptureClock.cachedBootCount()
        // The bounded call blocks its caller, so another thread waits on it: the receiver's own thread goes straight to the hook. Its own
        // daemon thread, not Dispatchers.IO: a pool already full of blocked work at shutdown must not cost the reading (W5 shutdown run).
        val waiter = Thread {
            try {
                BoundedCall.run(BoundedName.SHUTDOWN_READING, readingBudgetMs, log = { line -> timelineEvent(app, line) }) {
                    val boot = cachedBoot ?: com.baba.callvault.system.storage.repair.CaptureClock.bootCount(app)
                    readingWriter(app, com.baba.callvault.data.health.ClockReading(wall, elapsed, boot, com.baba.callvault.data.health.ReadingKind.SHUTDOWN))
                }
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true; name = BoundedName.SHUTDOWN_READING.key }
        try {
            waiter.start()
        } catch (t: Throwable) {
            done.countDown()
            runCatching { AppLogger.w(TAG, "The shutdown reading could not start its thread: ${t.javaClass.simpleName}") }
        }
        return ReadingInFlight(done, startedNs)
    }

    companion object {
        private const val TAG = "CV:ShutdownWd"
        internal const val READING_BUDGET_MS = 2_000L

        /** How long the receiver waits for the shutdown reading's commit; a test widens it so a loaded machine cannot cut the wait short. */
        @Volatile internal var readingBudgetMs: Long = READING_BUDGET_MS
        private const val BUDGET_MS = 4_000L
        private const val NS_PER_MS = 1_000_000L

        /** The commit of a reading; a test replaces it with one that hangs, to show the hook does not wait for it. */
        @Volatile internal var readingWriter: (Context, com.baba.callvault.data.health.ClockReading) -> Boolean =
            { app, reading -> com.baba.callvault.data.health.ExpectationHistory.of(app).addReading(reading) }
        internal fun resetReadingWriter() {
            readingWriter = { app, reading -> com.baba.callvault.data.health.ExpectationHistory.of(app).addReading(reading) }
        }

        fun filter() = IntentFilter(Intent.ACTION_SHUTDOWN)
    }
}
