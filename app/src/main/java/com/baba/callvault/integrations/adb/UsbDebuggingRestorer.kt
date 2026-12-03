/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.provider.Settings
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.diagnostics.LogUid
import com.baba.callvault.system.diagnostics.UsbOffLogWindow
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * What CallVault does when the phone switches USB debugging off by itself (Honor, Samsung — see
 * [UsbDebuggingRestorePolicy]).
 *
 * Every event is written to [UsbDebuggingEvents] with the phone's state, then either switched back on (screen off
 * or locked, so not the user) or left for the user's one tap on the notification. Once the recorder is back,
 * [captureLogsIfPending] saves what the phone logged around the moment, which names whoever wrote the switch.
 */
object UsbDebuggingRestorer {

    private const val TAG = "CV:UsbRestore"

    /** Lets a USB change that is still running finish before writing the switch back (see AdbShell's revive). */
    private const val SETTLE_MS = 1_500L
    private const val CONFIRM_WAIT_MS = 6_000L
    private const val POLL_MS = 250L

    /** Pending captures older than this have left the log ring anyway. */
    private const val CAPTURE_MAX_AGE_MS = 12 * 60 * 60 * 1000L

    /**
     * Called the moment USB debugging is proven off. Blocks for a few seconds; call it off the main thread.
     *
     * @param needsAdb the recorder runs over CallVault's own ADB.
     * @return true when USB debugging is back on and `adbd` is running.
     */
    fun onUsbDebuggingOff(context: Context, needsAdb: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val snapshot = UsbOffSnapshot.capture(context)
        // A fresh verdict (this runs off the main thread): Auto Blocker's off is never written back (N2-113).
        val autoBlocked = runCatching { AutoBlocker.isBlocking(context) }
            .onFailure { UsbDebuggingEvents.record(context, SafeLine.of(AdbLines.UDR_AB_CHECK_THREW)) }
            .getOrDefault(true)
        val decision = UsbDebuggingRestorePolicy.decide(
            needsAdb = needsAdb,
            hasGrant = AdbShell.hasWriteSecureSettings(context),
            screenOn = snapshot.screenOn,
            locked = snapshot.locked,
            recentRestores = UsbDebuggingEvents.recentRestores(context),
            now = now,
            autoBlocked = autoBlocked,
            // BabApps #497: in "only during calls" a USB debugging switched off is never switched back on by us.
            duringCallsMode = DuringCallsWd.isActive(context),
        )
        if (autoBlocked) {
            val verdict: AutoBlockerVerdict = AutoBlocker.cachedVerdict()
            UsbDebuggingEvents.record(context, SafeLine.of(AdbLines.UDR_NONE_BLOCKING, Arg.code(verdict)))
        }
        UsbDebuggingEvents.record(context, SafeLine.of(AdbLines.UDR_WENT_OFF, Arg.line(snapshot.line()), Arg.code(decision)))
        UsbDebuggingEvents.addPending(context, now)
        AppLogger.i(TAG, "USB debugging went off ($snapshot); decision=$decision")
        if (decision != UsbRestore.RESTORE) return false

        settle(SETTLE_MS)
        // Round 2 (M1): the paired off and the recorder's death land after the USB off; asked again right before the write (and in turnOn).
        if (blockedNow(context)) return false
        UsbDebuggingEvents.addRestore(context, now)
        return turnOn(context, why = AUTOMATIC)
    }

    private const val AUTOMATIC = "automatic"

    /** The two reasons callers give, as words; any other text reads `unspecified` (a reason is never copied into a line). */
    private fun whyWord(why: String): AdbLines = when (why) {
        AUTOMATIC -> AdbLines.UDR_WHY_AUTOMATIC
        "user tap" -> AdbLines.UDR_WHY_USER_TAP
        else -> AdbLines.UDR_WHY_OTHER
    }

    /** Test seam: the settle wait. A test makes Auto Blocker strike inside it. */
    @Volatile internal var settle: (Long) -> Unit = { Thread.sleep(it) }

    /** A fresh Auto Blocker verdict right before an automatic write; a throw counts as blocking. Logged always on when it stops the write. */
    private fun blockedNow(context: Context): Boolean {
        val blocked = runCatching { AutoBlocker.isBlocking(context) }.getOrDefault(true)
        if (blocked) {
            val verdict: AutoBlockerVerdict = AutoBlocker.cachedVerdict()
            UsbDebuggingEvents.record(context, SafeLine.of(AdbLines.UDR_STOPPED_BLOCKING, Arg.code(verdict)))
        }
        return blocked
    }

    /**
     * Writes USB debugging on and waits for `adbd`. [alsoChargingAdb] also switches on Honor/Huawei's
     * "Allow ADB debugging in 'Charge only' mode" — only on the user's own tap, since it is their Developer option.
     */
    fun turnOn(context: Context, why: String, alsoChargingAdb: Boolean = false): Boolean {
        val cr = context.contentResolver
        // The user's own tap is theirs; only the automatic restore re-asks Auto Blocker, right before each write.
        if (alsoChargingAdb && UsbOffSnapshot.chargingAdb(context) == 0 && !(why == AUTOMATIC && AutoBlocker.isBlocking(context))) {
            val wrote = AdbSettingsWriter.write(context, UsbOffSnapshot.CHARGING_ADB, "1").written
            val wroteWord = AdbWords.word(if (wrote) AdbLines.WORD_OK else AdbLines.WORD_REFUSED)
            val nowWord = UsbOffSnapshot.chargingAdb(context)?.let { Arg.status(it) } ?: AdbWords.word(AdbLines.WORD_NULL)
            UsbDebuggingEvents.record(context, SafeLine.of(AdbLines.UDR_CHARGING_ADB, wroteWord, nowWord))
        }
        if (why == AUTOMATIC && blockedNow(context)) return false
        val write = AdbSettingsWriter.write(context, AdbSettingsWriter.USB, "1")
        val wrote = write.written || write.alreadySet // already on: nothing to write
        // BabApps #497: only our own automatic write makes the switch ours to offer to turn off; the user's tap makes it theirs.
        when (UsbOwnerMark.afterTurnOn(automatic = why == AUTOMATIC, written = write.written)) {
            UsbOwnerMark.Action.MARK_OURS -> UsbOnOwnerStore(context).markOurs(BootCount.now(context))
            UsbOwnerMark.Action.CLEAR -> UsbOnOwnerStore(context).clear()
            UsbOwnerMark.Action.NONE -> Unit
        }
        if (!wrote) AppLogger.w(TAG, "Could not write adb_enabled: ${write.outcome} (${write.trail})")

        val deadline = System.currentTimeMillis() + CONFIRM_WAIT_MS
        var running = false
        while (System.currentTimeMillis() < deadline) {
            running = AdbShell.adbdState() == AdbdState.RUNNING
            if (running) break
            Thread.sleep(POLL_MS)
        }
        val setting = runCatching { Settings.Global.getInt(cr, "adb_enabled", -1) }.getOrDefault(-1)
        val line = SafeLine.of(
            AdbLines.UDR_TURNED_ON, AdbWords.word(whyWord(why)), AdbWords.word(if (wrote) AdbLines.WORD_OK else AdbLines.WORD_REFUSED), Arg.status(setting),
            if (running) AdbWords.word(AdbLines.WORD_RUNNING) else Arg.code(AdbShell.adbdState()),
        )
        UsbDebuggingEvents.record(context, line)
        AppLogger.i(TAG, line.render().trim())
        return running
    }

    /** `pid=<pid> <process>` for each of [pids] that [ps] lists, in its order; the process is a known base name or `[other]`, never its arguments. */
    private fun pidNames(ps: String?, pids: Set<Int>): Arg {
        val rows = ps?.lineSequence()?.mapNotNull { row ->
            val cols = row.trim().split(Regex("\\s+"), limit = 3)
            val pid = cols.getOrNull(1)?.toIntOrNull()?.takeIf { it in pids } ?: return@mapNotNull null
            Arg.line(SafeLine.of(AdbLines.UDR_PID, Arg.pid(pid), Arg.process(cols.getOrNull(2).orEmpty(), cols.getOrNull(0))))
        }?.toList().orEmpty()
        return Arg.list(rows, ListSep.COMMA)
    }

    /**
     * Saves the phone's own log lines from around each USB-debugging-off event not yet captured. Needs the
     * recorder (shell uid reads the whole log); call it when the recorder connects, off the main thread.
     */
    fun captureLogsIfPending(context: Context) {
        val pending = UsbDebuggingEvents.pending(context)
        if (pending.isEmpty()) return
        val service = RecorderConnection.service ?: return
        val now = System.currentTimeMillis()
        for (at in pending) {
            if (now - at > CAPTURE_MAX_AGE_MS) {
                UsbDebuggingEvents.clearPending(context, at)
                continue
            }
            // Too soon: the trailing part of the window has not been logged yet. Wait for it here (this runs on its
            // own thread) — a recorder that is back within seconds is the normal case, and nothing calls again later.
            val wait = UsbOffLogWindow.TRAIL_MS - (System.currentTimeMillis() - at)
            if (wait > 0) Thread.sleep(wait)
            val raw = runCatching { service.diagnosticDump("logcat_since", UsbOffLogWindow.startStamp(at)) }
                .onFailure { AppLogger.d(TAG, "log window read failed: ${it.message}") }
                .getOrNull() ?: continue
            val kept = UsbOffLogWindow.select(raw.lineSequence(), at)
            val ps = runCatching { service.diagnosticDump("processes", null) }.getOrNull()
            val names = UsbOffLogWindow.processNames(ps, UsbOffLogWindow.pidsOf(kept))
            // G12-B (the §3.9 rule): each line is a typed template or a skeleton before it is stored, the system report's path
            // (SystemLineRender). A CV: line is ours only with a pid of ours in this dump's ps (this log has no uid column).
            val ourPids = LogUid.ourPids(ps, context.packageName)
            val shaped = kept.foldRight(AdbWords.word(AdbLines.WORD_EMPTY)) { raw, rest ->
                Arg.line(SafeLine.of(AdbLines.UDR_LOG_LINE, Arg.systemLine(raw, context.applicationInfo.uid, ourPids), rest))
            }
            UsbDebuggingEvents.record(
                context,
                SafeLine.of(
                    AdbLines.UDR_CAPTURE, Arg.count(kept.size),
                    if (names.isEmpty()) AdbWords.word(AdbLines.WORD_EMPTY) else Arg.line(SafeLine.of(AdbLines.UDR_PIDS, pidNames(ps, names.keys))),
                    shaped,
                ),
            )
            UsbDebuggingEvents.clearPending(context, at)
        }
    }
}
