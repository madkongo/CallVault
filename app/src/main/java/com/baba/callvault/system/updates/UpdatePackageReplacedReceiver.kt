/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.BuildConfig
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderServerLauncher
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * Fires after THIS app was replaced by an update. When the updater initiated that install (the
 * pending tag is set), posts the success notification and clears all updater state. Updates
 * installed by other means (manual sideload, Obtainium) simply clear any stale state silently.
 *
 * **WRITE_SECURE_SETTINGS self-heal (the 1.4.0 incremental-update incident).** An install-over
 * (Obtainium / manual sideload — NOT the in-app updater, which re-grants inline) DROPS the app's
 * runtime WRITE_SECURE_SETTINGS grant. Without it the app can't re-enable Wireless debugging, so it
 * can never reconnect ADB to relaunch the recorder daemon → recording silently dies until a clean
 * reinstall. We recover WITHOUT a reinstall: right after replacement a transport often still
 * survives — loopback (offline mode; `service.adb.tcp.port` persists) or Wireless debugging that
 * wasn't turned off yet — and [RecorderServerLauncher.ensureServerRunning] → [AdbShell.ensureConnected]
 * self-grants WRITE_SECURE_SETTINGS over that shell (`pm grant`) and relaunches the daemon. When no
 * transport survives (WD off + offline mode off) the app can't self-heal here; Home then surfaces the
 * `UPDATE_REGRANT_NEEDED` status telling the user to toggle Wireless debugging on once.
 */
class UpdatePackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val preferences = AppPreferences(context)
        val pendingTag = preferences.getPendingUpdateTag()
        // The tag text is not printed (it is a release name from the network); whether it names THIS version is the fact that matters.
        val namesThisVersion = pendingTag != null && pendingTag.removePrefix("v") == BuildConfig.VERSION_NAME.removePrefix("v")
        SetupLog.i(LOG, SafeLine.of(SetupLines.UPDATE_PACKAGE_REPLACED, Arg.appVersion(), Arg.flag(pendingTag != null), Arg.flag(namesThisVersion)))

        if (pendingTag != null) {
            UpdateNotifications.showUpdateSuccess(context, BuildConfig.VERSION_NAME)
        }
        preferences.setPendingUpdateTag(null)
        preferences.setAvailableUpdateTag(null)
        preferences.setLastNotifiedUpdateTag(null)
        UpdateNotifications.cancelAvailable(context)
        UpdateManager.cleanupDownloadCache(context)

        recoverAfterReplace(context.applicationContext, installerOurs = pendingTag != null)
    }

    /**
     * Puts the app back on its feet after an install-over, off the broadcast thread.
     *
     * **The rule lives in [PostUpdateRecovery] and its invariant is that the recorder always comes
     * back.** This used to return early whenever `WRITE_SECURE_SETTINGS` survived the update, reasoning
     * that there was nothing left to heal — and that reasoning cost a real 13-minute call on
     * 2026-09-06. An update stops our foreground services and kills the privileged daemon whatever
     * happens to the grant; the next call then woke the app, started recording, and wrote nothing
     * because there was no daemon to capture through. Healing the grant was only ever half the job.
     *
     * [AdbShell.tryHealWriteSecureSettings] is used INSTEAD of relying on the daemon launcher, because
     * when the daemon survived the update [RecorderServerLauncher.ensureServerRunning] early-returns on
     * the already-connected binder and never reaches the self-grant. It runs over any transport that is
     * ALREADY up, so it causes no adbd churn, and is a harmless no-op when none is — Home's banner then
     * guides the one-time WD toggle.
     *
     * [RecorderBackend.ensureRunning] is a no-op when the daemon is already connected, and it also
     * starts the keep-alive service, which is the other thing the replace stopped.
     */
    private fun recoverAfterReplace(context: Context, installerOurs: Boolean) {
        val mode = AppPreferences(context).getPrivilegedMode()
        val grantSurvived = !mode.needsShizuku && AdbShell.hasWriteSecureSettings(context)
        val plan = PostUpdateRecovery.plan(mode, grantSurvived, AppPreferences(context).isVoipRecordingEnabled())
        SetupLog.i(
            LOG,
            SafeLine.of(
                SetupLines.UPDATE_APP_REPLACED, Arg.code(mode), Arg.flag(grantSurvived),
                Arg.line(
                    SafeLine.of(
                        SetupLines.UPDATE_PLAN, Arg.flag(plan.healGrant), Arg.flag(plan.ensureRecorder), Arg.flag(plan.restartShizukuService),
                        Arg.flag(plan.restartKeepAlive),
                    ),
                ),
            ),
        )

        val ports = ReplacePorts(
            startKeepAlive = {
                runCatching { DaemonKeepAliveService.start(context) }
                    .onFailure { SetupLog.w(LOG, SafeLine.of(SetupLines.UPDATE_KEEP_ALIVE_FAILED, Arg.failure(it))) }
            },
            // The spinner or the confirm notice (4731) always goes: an outside installer replacing us mid-spinner clears it too (W3-G17 2.3).
            cancelSpinner = { UpdateNotifications.cancelProgress(context) },
            // Shizuku's user service survives the replace holding a path to an APK that no longer
            // exists. It keeps answering, so nothing looks wrong, until a call needs the scrcpy jar and
            // there is nothing to extract it from — measured on the OP9 as a call that recorded 0 bytes
            // and reported success. Shizuku only restarts a service whose version changed, so a
            // same-version reinstall (every development install) needs this too.
            //
            // NOT a bare `ShizukuBackend.stop(remove = true)`, which is what this was. Shizuku does
            // not kill the process when asked to remove it, a live binder is never dropped by a
            // plain stop, and the ensureRunning below then "reused" the stale service and had it
            // kill the fresh one. Measured on the OP9 on 2026-09-20; the call that followed the
            // update recorded nothing.
            //
            // Only a host running from the replaced APK. A blind retire could tear down the fresh recorder
            // that the app start or the keep-alive brought up a moment earlier (OP9, 2026-11-03). A stale
            // host that is not connected yet is caught by ensureRunning's own check when it arrives.
            retireStale = {
                runCatching { RecorderBackend.retireIfStale(context.applicationInfo.sourceDir) }
                    .onFailure { SetupLog.w(LOG, SafeLine.of(SetupLines.UPDATE_RETIRE_FAILED, Arg.failure(it))) }
            },
            heal = { runCatching { AdbShell.tryHealWriteSecureSettings(context) }.getOrDefault(false) },
            ensureRunning = {
                runCatching { RecorderBackend.ensureRunning(context) }
                    .onFailure { SetupLog.w(LOG, SafeLine.of(SetupLines.UPDATE_RESTART_FAILED, Arg.failure(it))) }
            },
            abandonStaleSessions = {
                runCatching {
                    UpdateInstaller.abandonOwnSessions(context, context.packageName, context.packageManager.packageInstaller) { CallEndLog.record(context, it) }
                }
            },
            readCall = { UpdateCallGate.read(context) },
            say = { line -> SetupLog.i(LOG, line) },
        )
        runFirst(plan, ports)
        Thread { runThen(plan, installerOurs, ports) }.apply { isDaemon = true; name = "cv-post-update-recover" }.start()
    }

    /** What recovery touches, as a seam so the ORDER is testable with a recording fake (W3-G17 14.7 L3). */
    internal class ReplacePorts(
        val startKeepAlive: () -> Unit,
        val cancelSpinner: () -> Unit,
        val retireStale: () -> Unit,
        val heal: () -> Boolean,
        val ensureRunning: () -> Unit,
        val abandonStaleSessions: () -> Unit,
        val readCall: () -> UpdateCallGate.Verdict,
        val say: (SafeLine) -> Unit,
    )

    private enum class InstallerKind { OURS, OUTSIDE }
    private enum class CallAtReplace { UP, NONE, UNKNOWN }

    internal companion object Order {
        /**
         * On the broadcast thread, FIRST: the keep-alive is a foreground service, and from Android 12 an app
         * in the background may only start one inside a short exemption window — which MY_PACKAGE_REPLACED
         * grants while the broadcast is being processed. Starting it after the daemon work below (which
         * took ~6 s when measured) would fall outside that window and be refused. The spinner cancel is a local
         * NotificationManager call and follows it.
         */
        fun runFirst(plan: PostUpdateRecovery.Plan, ports: ReplacePorts) {
            if (plan.restartKeepAlive) ports.startKeepAlive()
            ports.cancelSpinner()
        }

        /** Off the broadcast thread: the recorder comes back FIRST; G17's additions (stale sessions, the call read, the line) run after it. */
        fun runThen(plan: PostUpdateRecovery.Plan, installerOurs: Boolean, ports: ReplacePorts) {
            if (plan.restartShizukuService) ports.retireStale()
            val healed = if (plan.healGrant) ports.heal() else false
            if (plan.ensureRecorder) ports.ensureRunning()
            ports.say(SafeLine.of(SetupLines.UPDATE_RECOVERY_DONE, Arg.flag(healed)))
            ports.abandonStaleSessions()
            val call = when (ports.readCall()) {
                UpdateCallGate.Verdict.UP -> CallAtReplace.UP
                UpdateCallGate.Verdict.FREE -> CallAtReplace.NONE
                UpdateCallGate.Verdict.UNKNOWN -> CallAtReplace.UNKNOWN
            }
            ports.say(SafeLine.of(SystemLines.UPDATE_REPLACED_CALL, Arg.code(if (installerOurs) InstallerKind.OURS else InstallerKind.OUTSIDE), Arg.code(call)))
        }

        private val LOG = SetupTag.UPDATE_REPLACED_RECV
    }
}
