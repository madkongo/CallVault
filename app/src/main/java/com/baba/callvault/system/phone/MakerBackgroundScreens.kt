/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.phone

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.net.toUri
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The phone maker's own "background / autostart" screen, found by ASKING THIS PHONE (W3-G08 §4.2, #365, N2-021). A maker's list of
 * explicit components is a list of things to probe, never a brand test: a candidate counts only when the phone has it, exported and
 * enabled, with a label of its own. Which TEXT the user reads is chosen elsewhere ([BatteryAdvice]); the OFFER of a button and of the Home
 * tip depends on this probe alone.
 *
 * Provenance of the candidates: dontkillmyapp.com (per-maker pages) and the AutoStarter list (judemanutd/AutoStarter,
 * AutoStartPermissionHelper). A name that a maker renamed simply stops resolving; a name that resolves but refuses the tap is handled by
 * [open] (App info instead, one typed line). Each package is declared in AndroidManifest.xml `<queries>` (a test holds the two together).
 *
 * G07-D uses [resolve] and [appInfo] (H-G07D): it never starts the screen itself.
 */
object MakerBackgroundScreens {

    /** The ordered probe list. The constant's name is the closed word the log line carries. */
    enum class Id(val packageName: String, val className: String) {
        XIAOMI_AUTOSTART("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        HUAWEI_STARTUP("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        HUAWEI_PROTECTED("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
        HUAWEI_APP_CONTROL("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
        HONOR_STARTUP("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        OPPO_STARTUP("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
        OPPO_STARTUP_APP("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
        OPPO_SAFE_STARTUP("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
        VIVO_BG_STARTUP("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        VIVO_WHITELIST("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
        SAMSUNG_BATTERY("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
        ONEPLUS_CHAIN_LAUNCH("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
        ASUS_AUTOSTART("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"),
        NOKIA_POWER_SAVER("com.evenwell.powersaving.g3", "com.evenwell.powersaving.g3.exception.PowerSaverExceptionActivity"),
        LETV_AUTOBOOT("com.letv.android.letvsafe", "com.letv.android.letvsafe.AutobootManageActivity"),
        HTC_PITROAD("com.htc.pitroad", "com.htc.pitroad.landingpage.activity.LandingPageActivity"),
        ITEL_AUTOBOOT("com.itel.autobootmanager", "com.itel.autobootmanager.activity.AutobootMainActivity"),
    }

    /** What the Settings row and the Home tip offer: the intent to start and the screen's own name for the button. */
    data class MakerScreen(val intent: Intent, val label: CharSequence)

    internal sealed interface Outcome {
        /** Every candidate answered "not on this phone". */
        data object None : Outcome

        /** At least one look failed and nothing was found: not a verdict; remembered for [UNKNOWN_TTL_MS] only. */
        data object Unknown : Outcome

        data class Found(val id: Id, val label: CharSequence) : Outcome
    }

    /**
     * The cache holds a verdict ([Outcome.Found] or [Outcome.None]) for the process. A failed look ([screen] null, [unknownAtMs] set)
     * is held for [UNKNOWN_TTL_MS] only: asked again after that, but never up to 17 package-manager looks on every Home resume
     * while the package manager is unhealthy.
     */
    private class Cached(val screen: MakerScreen?, val unknownAtMs: Long? = null)

    /** How long a failed look is not repeated. */
    internal const val UNKNOWN_TTL_MS = 60_000L

    @Volatile private var cached: Cached? = null
    private val toldProbeFailure = AtomicBoolean(false)

    /**
     * The probe as a pure function over [look] (the label of a candidate; null when the phone does not have it; a throw when the phone
     * could not say). The first candidate in list order that the phone has wins; a throw only matters when nothing is found.
     */
    internal fun probe(ids: List<Id> = Id.entries, onFailure: (Throwable) -> Unit = {}, look: (Id) -> CharSequence?): Outcome {
        var unknown = false
        for (id in ids) {
            val label = try {
                look(id)
            } catch (e: RuntimeException) {
                unknown = true
                onFailure(e)
                null
            }
            if (label != null && label.isNotBlank()) return Outcome.Found(id, label)
        }
        return if (unknown) Outcome.Unknown else Outcome.None
    }

    /**
     * Blocking (one package-manager look per candidate, at most [Id.entries] of them), so never on the main thread; cached per process.
     * null = none on this phone, or not known right now (a failed look is remembered for [UNKNOWN_TTL_MS]).
     */
    fun resolve(context: Context): MakerScreen? = resolve(context, SystemClock.elapsedRealtime())

    internal fun resolve(context: Context, nowMs: Long): MakerScreen? {
        val app = context.applicationContext
        val pm = app.packageManager
        return resolveWith(app, nowMs) { id ->
            val info = try {
                pm.getActivityInfo(ComponentName(id.packageName, id.className), 0)
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
            // Not exported or switched off: the tap would be refused, so it is not offered.
            if (info != null && info.exported && info.enabled) info.loadLabel(pm) else null
        }
    }

    /** [resolve] over a [look] (a seam for tests): the cached verdict, or one probe. */
    internal fun resolveWith(app: Context, nowMs: Long, look: (Id) -> CharSequence?): MakerScreen? {
        cached?.let { c ->
            val at = c.unknownAtMs
            if (at == null || nowMs - at in 0 until UNKNOWN_TTL_MS) return c.screen
        }
        val outcome = probe(onFailure = { tellProbeFailed(app, it) }, look = look)
        return when (outcome) {
            is Outcome.Found -> MakerScreen(Intent().setComponent(ComponentName(outcome.id.packageName, outcome.id.className)), outcome.label)
                .also { cached = Cached(it) }
            Outcome.None -> {
                cached = Cached(null)
                null
            }
            Outcome.Unknown -> {
                cached = Cached(null, unknownAtMs = nowMs)
                null
            }
        }
    }

    /** This app's own App info page: the one screen every phone has. */
    fun appInfo(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData("package:${context.packageName}".toUri())

    /** The tap: [screen] when the phone resolved one, else App info. A refused screen falls back to App info, with one typed line. */
    fun open(context: Context, screen: MakerScreen?) = open(context, screen) { context.startActivity(it) }

    internal fun open(context: Context, screen: MakerScreen?, start: (Intent) -> Unit) {
        // A copy each time, so the stored intent is never changed; a non-Activity context needs a new task.
        fun fresh(source: Intent) = Intent(source).also { if (context !is Activity) it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        if (screen != null) {
            try {
                start(fresh(screen.intent))
                return
            } catch (e: RuntimeException) {
                tellRefused(context, screen, e)
            }
        }
        try {
            start(fresh(appInfo(context)))
        } catch (e: RuntimeException) {
            UsbDebuggingEvents.record(context, SafeLine.of(SystemLines.MAKER_APPINFO_REFUSED, Arg.cls(e)))
        }
    }

    private fun tellRefused(context: Context, screen: MakerScreen, e: RuntimeException) {
        val component = screen.intent.component
        val id = Id.entries.firstOrNull { component != null && it.className == component.className && it.packageName == component.packageName }
        UsbDebuggingEvents.record(
            context,
            if (id != null) SafeLine.of(SystemLines.MAKER_SCREEN_REFUSED, Arg.code(id), Arg.cls(e))
            else SafeLine.of(SystemLines.MAKER_SCREEN_REFUSED_UNLISTED, Arg.cls(e)),
        )
    }

    /** One line per process: the look's failure class, never its message (a dead package manager would otherwise repeat on every resume). */
    private fun tellProbeFailed(context: Context, e: Throwable) {
        if (!toldProbeFailure.compareAndSet(false, true)) return
        UsbDebuggingEvents.record(context, SafeLine.of(SystemLines.MAKER_PROBE_FAILED, Arg.cls(e)))
    }

    internal fun forgetForTest() {
        cached = null
        toldProbeFailure.set(false)
    }
}
