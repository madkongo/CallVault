/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/**
 * BabApps #463 round 2 (M5, coordinator decision): the unlock re-apply needs POSITIVE evidence that the user did not switch it off.
 * 1. The recorder's user/tool probe at the off said "not the user" ([Probe.NO]).
 * 2. Else, only where the app holds usage access: no Settings, developer-options or SystemUI activity came to the foreground in the
 *    [WINDOW_MS] before the off. CallVault does not declare PACKAGE_USAGE_STATS, so this holds only where the op was granted (for example
 *    with `appops`); otherwise it is NO_ACCESS.
 * Anything else is no evidence: nothing is written, the wish becomes ASKING and the user gets the notice with its one tap "Turn on".
 */
object UnlockReapplyEvidence {
    const val WINDOW_MS = 15_000L
    const val SYSTEM_UI = "com.android.systemui"
    private const val READ_CAP_MS = 500L

    enum class Usage(val text: String) {
        CLEAN("usage events: no Settings or SystemUI screen came to the foreground before the off"),
        USER_SEEN("usage events: a Settings or SystemUI screen came to the foreground before the off"),
        NO_ACCESS("usage events: CallVault has no usage access"),
        FAILED("usage events: the read failed"),
    }

    enum class Verdict(val reapply: Boolean, val text: String) {
        PROBE_NOT_USER(true, "the recorder's probe saw nobody at Settings"),
        USAGE_CLEAN(true, "the probe could not answer; the usage events show no Settings or SystemUI screen"),
        USAGE_USER_SEEN(false, "the probe could not answer; the usage events show a Settings or SystemUI screen"),
        NONE(false, "no positive evidence (the probe could not answer and there are no usage events to read)"),
    }

    /** Pure: the probe first, then the usage events. */
    fun decide(userSurface: Probe, usage: () -> Usage): Pair<Verdict, Usage?> {
        if (userSurface == Probe.NO) return Verdict.PROBE_NOT_USER to null
        if (userSurface == Probe.YES) return Verdict.USAGE_USER_SEEN to null // never reached for OEM_UNLOCK_REVERT; kept total
        val u = usage()
        return when (u) {
            Usage.CLEAN -> Verdict.USAGE_CLEAN
            Usage.USER_SEEN -> Verdict.USAGE_USER_SEEN
            Usage.NO_ACCESS, Usage.FAILED -> Verdict.NONE
        } to u
    }

    /** Test seam: the usage look. Production reads UsageStatsManager. */
    @Volatile internal var usageLook: (Context, Long) -> Usage = ::readUsage

    /** The foreground packages in the [WINDOW_MS] before [offAtWall], read only with usage access. Off the main thread. */
    fun readUsage(context: Context, offAtWall: Long): Usage {
        val app = context.applicationContext
        val allowed = runCatching {
            app.getSystemService(AppOpsManager::class.java)
                ?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
        if (!allowed) return Usage.NO_ACCESS
        return runCatching {
            val usm = app.getSystemService(UsageStatsManager::class.java) ?: return Usage.FAILED
            val watched = RecorderWdEvidence.settingsPackages(app) + SYSTEM_UI + "com.android.settings"
            val events = usm.queryEvents(offAtWall - WINDOW_MS, offAtWall + 1) ?: return Usage.FAILED
            val e = UsageEvents.Event()
            // Bounded: a 15 s window holds few events, and a slow read past the cap is no evidence (FAILED), never clean.
            val deadline = android.os.SystemClock.elapsedRealtime() + READ_CAP_MS
            while (events.hasNextEvent()) {
                if (android.os.SystemClock.elapsedRealtime() > deadline) return Usage.FAILED
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED && e.packageName in watched) return Usage.USER_SEEN
            }
            Usage.CLEAN
        }.getOrDefault(Usage.FAILED)
    }
}

/**
 * The #463 re-apply count of THIS boot (Kotlin L1, round 2): kept on disk keyed on boot_count, so a keep-alive recreated in the same boot does
 * not get a second re-apply. A phone with no boot_count (-1) keeps it in memory for the process.
 */
@com.baba.callvault.utils.DurablePrefs(offMain = "read and written only from the Wireless debugging watch thread (WdUnlockReapply)")
object UnlockReapplyCount {
    private const val FILE = "cv_unlock_reapply"
    private const val K_COUNT = "count"
    private const val K_BOOT = "boot"
    @Volatile private var memory = 0

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun get(context: Context): Int {
        val boot = FirstUnlock.bootCount(context)
        if (boot < 0) return memory
        val p = prefs(context)
        return if (p.getInt(K_BOOT, Int.MIN_VALUE) == boot) p.getInt(K_COUNT, 0) else 0
    }

    /** One more re-apply in this boot; returns the new count. */
    fun increment(context: Context): Int {
        val boot = FirstUnlock.bootCount(context)
        val n = get(context) + 1
        if (boot < 0) { memory = n; return n }
        if (!prefs(context).edit().putInt(K_BOOT, boot).putInt(K_COUNT, n).commit()) {
            runCatching { TransportTimeline.event(context, SafeLine.of(WdLines.WD_UNLOCK_COUNT_NOT_WRITTEN)) }
        }
        return n
    }

    internal fun forgetForTest(context: Context) { memory = 0; prefs(context).edit().clear().commit() }
}
