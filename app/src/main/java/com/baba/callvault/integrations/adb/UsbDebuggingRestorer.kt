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
import android.provider.Settings
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.diagnostics.FrameworkVocabulary
import com.baba.callvault.system.diagnostics.LineSkeleton
import com.baba.callvault.system.diagnostics.LogUid
import com.baba.callvault.system.diagnostics.ReportPackages
import com.baba.callvault.system.diagnostics.UsbOffLogWindow
import com.baba.callvault.utils.AppLogger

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
            .onFailure { UsbDebuggingEvents.record(context, "USB debugging restore: the Auto Blocker check threw; not restoring (an unknown verdict writes nothing)") }
            .getOrDefault(true)
        val decision = UsbDebuggingRestorePolicy.decide(
            needsAdb = needsAdb,
            hasGrant = AdbShell.hasWriteSecureSettings(context),
            screenOn = snapshot.screenOn,
            locked = snapshot.locked,
            recentRestores = UsbDebuggingEvents.recentRestores(context),
            now = now,
            autoBlocked = autoBlocked,
        )
        if (autoBlocked) {
            val verdict: AutoBlockerVerdict = AutoBlocker.cachedVerdict()
            UsbDebuggingEvents.record(context, "USB debugging restore: NONE, Samsung Auto Blocker is blocking (${verdict.name}); writing it back would only restart the fight")
        }
        UsbDebuggingEvents.record(context, "USB debugging went OFF: $snapshot → $decision")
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

    /** Test seam: the settle wait. A test makes Auto Blocker strike inside it. */
    @Volatile internal var settle: (Long) -> Unit = { Thread.sleep(it) }

    /** A fresh Auto Blocker verdict right before an automatic write; a throw counts as blocking. Logged always on when it stops the write. */
    private fun blockedNow(context: Context): Boolean {
        val blocked = runCatching { AutoBlocker.isBlocking(context) }.getOrDefault(true)
        if (blocked) {
            val verdict: AutoBlockerVerdict = AutoBlocker.cachedVerdict()
            UsbDebuggingEvents.record(context, "USB debugging restore: stopped before the write, Samsung Auto Blocker is blocking now (${verdict.name})")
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
            UsbDebuggingEvents.record(
                context,
                "  allow_charging_adb write=${if (wrote) "ok" else "refused"} now=${UsbOffSnapshot.chargingAdb(context)}",
            )
        }
        if (why == AUTOMATIC && blockedNow(context)) return false
        val write = AdbSettingsWriter.write(context, AdbSettingsWriter.USB, "1")
        val wrote = write.written || write.alreadySet // already on: nothing to write
        if (!wrote) AppLogger.w(TAG, "Could not write adb_enabled: ${write.outcome} (${write.trail})")

        val deadline = System.currentTimeMillis() + CONFIRM_WAIT_MS
        var running = false
        while (System.currentTimeMillis() < deadline) {
            running = AdbShell.adbdState() == AdbdState.RUNNING
            if (running) break
            Thread.sleep(POLL_MS)
        }
        val setting = runCatching { Settings.Global.getInt(cr, "adb_enabled", -1) }.getOrDefault(-1)
        val line = "  turned back on ($why): write=${if (wrote) "ok" else "refused"} adb_enabled=$setting " +
            "adbd=${if (running) "running" else AdbShell.adbdState()}"
        UsbDebuggingEvents.record(context, line)
        AppLogger.i(TAG, line.trim())
        return running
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
        // Read once for every pending event (review L9).
        val shaper by lazy { LineSkeleton(FrameworkVocabulary.load(context).words, ReportPackages.kept(context.packageName)) }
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
            // G12-B (the §3.9 rule): the same path as the system report. A CV: line is ours only with a pid of ours in this
            // dump's ps (this log has no uid column); every other line is a typed template or a skeleton before it is stored.
            val shaped = UsbOffLogWindow.shape(kept, shaper, AppLogger::redactForReport, context.applicationInfo.uid, LogUid.ourPids(ps, context.packageName))
            UsbDebuggingEvents.record(context, buildString {
                append("  phone log around the event (${kept.size} lines)")
                if (names.isNotEmpty()) append("; pids: ").append(names.entries.joinToString { "${it.key}=${it.value}" })
                shaped.forEach { append("\n    ").append(it) }
            })
            UsbDebuggingEvents.clearPending(context, at)
        }
    }
}
