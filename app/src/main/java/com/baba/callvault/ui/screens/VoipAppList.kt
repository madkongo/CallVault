/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.data.voip.VoipTelecomDeclared
import com.baba.callvault.services.recording.VoipCallAppFilter
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend

/**
 * One app in the per-app list. [isProtected]: used for calls on this phone or registered for calls (kept out of "Turn all off").
 * [isUserMarked]: the user's "Treat as a calling app". [voiceSeen]: voice audio seen but not recorded as a call (the quiet surface).
 */
data class CallingApp(
    val packageName: String,
    val label: String,
    val isProtected: Boolean = false,
    val isUserMarked: Boolean = false,
    val voiceSeen: VoipCallApps.PairSeen? = null,
)

/** The list in two groups; [dropped] counts packages one bad read left out (read by G12's report line, #442). */
data class AppListResult(val callingApps: List<CallingApp>, val otherApps: List<CallingApp>, val dropped: Int) {
    val all: List<CallingApp> get() = callingApps + otherApps
}

/** What the list reads about one package; the phone fills it in, a test builds it by hand. */
data class AppFacts(
    val packageName: String,
    val label: String,
    val hasLauncher: Boolean,
    val declaresConnectionService: Boolean,
    val requestedPermissions: List<String>,
    val isSystem: Boolean,
)

object VoipAppList {

    private const val TAG = "CV:VoipAppList"

    /**
     * The grouping, pure. Kept: (launcher or ConnectionService or MANAGE_OWN_CALLS) and requests RECORD_AUDIO and a calling app by
     * [VoipCallAppFilter.isCallApp] (drops `com.android.phone`, `android` and other launcher-less system packages). **Calling apps** =
     * [VoipCallApps.isProtected]; **Other apps** = the rest. Grouping is presentation only: storage stays the exclusion set.
     */
    fun classify(
        facts: List<AppFacts>,
        marked: Set<String>,
        seen: Set<String>,
        seeds: Set<String>,
        voiceSeen: Map<String, VoipCallApps.PairSeen>,
    ): AppListResult {
        val kept = facts.filter { f ->
            val declares = f.declaresConnectionService || VoipTelecomDeclared.MANAGE_OWN_CALLS in f.requestedPermissions
            "android.permission.RECORD_AUDIO" in f.requestedPermissions && (f.hasLauncher || declares) &&
                VoipCallAppFilter.isCallApp(listOf(VoipCallAppFilter.PackageFacts(f.packageName, f.isSystem, f.hasLauncher)))
        }
        val apps = kept.map { f ->
            val declares = f.declaresConnectionService || VoipTelecomDeclared.MANAGE_OWN_CALLS in f.requestedPermissions
            val standing = VoipCallApps.standing(f.packageName, declares, marked)
            CallingApp(
                packageName = f.packageName,
                label = f.label,
                isProtected = VoipCallApps.isProtected(standing, f.packageName, seen, seeds),
                isUserMarked = f.packageName in marked,
                voiceSeen = voiceSeen[f.packageName],
            )
        }.sortedBy { it.label.lowercase() }
        val (calling, other) = apps.partition { it.isProtected }
        return AppListResult(calling, other, dropped = 0)
    }

    /** Whether [app] matches a search: the label or the package name, without regard to case. Blank matches all. */
    fun matches(app: CallingApp, query: String): Boolean {
        val q = query.trim()
        return q.isEmpty() || app.label.contains(q, ignoreCase = true) || app.packageName.contains(q, ignoreCase = true)
    }

    /** The apps "Turn all off" would switch off in [group]: not protected, not already off. */
    fun turnOffTargets(group: List<CallingApp>, excluded: Set<String>): List<CallingApp> =
        group.filter { !it.isProtected && it.packageName !in excluded }

    /** The apps "Turn all off" leaves on, named in its dialog: protected and currently on. */
    fun staysOn(group: List<CallingApp>, excluded: Set<String>): List<CallingApp> =
        group.filter { it.isProtected && it.packageName !in excluded }

    /**
     * Loads the list off the main thread. One package that cannot be read is dropped and counted, never the whole list (it used to be
     * emptied by one exception). Also prunes what no longer applies to a package that is gone (M11.6) and runs the one-time seed.
     */
    suspend fun load(context: Context): AppListResult {
        val pm = context.packageManager
        val infos = runCatchingSuspend {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }.onFailure { AppLogger.w(TAG, "Could not list installed packages: ${it.javaClass.simpleName}") }.getOrNull()
            ?: return AppListResult(emptyList(), emptyList(), dropped = 0)
        var dropped = 0
        val connectionServices = runCatchingSuspend {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(Intent(VoipTelecomDeclared.CONNECTION_SERVICE_ACTION), 0).mapNotNull { it.serviceInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())
        val facts = infos.filter { it.packageName != context.packageName }.mapNotNull { info ->
            runCatchingSuspend { factsOf(pm, info, connectionServices) }.getOrElse { dropped++; null }
        }
        val installedNames = infos.map { it.packageName }.toSet()
        runCatchingSuspend { VoipCallApps.pruneGone(context) { it in installedNames } }
        try { seedOnce(context, facts) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { AppLogger.w(TAG, "The per-app seed was not saved: ${e.javaClass.simpleName}") }
        val marked = AppPreferences(context).getVoipUserCallApps()
        val voiceSeen = VoipCallApps.pairsSeen(context).associateBy { it.pkg }
        return classify(facts, marked, VoipCallApps.seen(context), VoipCallApps.seeds(context), voiceSeen).copy(dropped = dropped)
    }

    /**
     * The counts for the report's settings block (G12-A2, #442): the same grouping as [load], read with no side effect (no prune, no
     * seed), so exporting a report never changes what the list will show. Null when the packages cannot be listed.
     */
    fun countsForReport(context: Context): com.baba.callvault.system.diagnostics.ReportSettingsBlock.AppListCounts? {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val infos = runCatching { pm.getInstalledPackages(PackageManager.GET_PERMISSIONS) }.getOrNull() ?: return null
        val connectionServices = runCatching {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(Intent(VoipTelecomDeclared.CONNECTION_SERVICE_ACTION), 0).mapNotNull { it.serviceInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())
        var dropped = 0
        val facts = infos.filter { it.packageName != context.packageName }.mapNotNull { info ->
            runCatching { factsOf(pm, info, connectionServices) }.getOrElse { dropped++; null }
        }
        val marked = AppPreferences(context).getVoipUserCallApps()
        val result = classify(facts, marked, VoipCallApps.seen(context), VoipCallApps.seeds(context), VoipCallApps.pairsSeen(context).associateBy { it.pkg })
        return com.baba.callvault.system.diagnostics.ReportSettingsBlock.AppListCounts(result.callingApps.size, result.otherApps.size, dropped)
    }

    private fun factsOf(pm: PackageManager, info: PackageInfo, connectionServices: Set<String>): AppFacts {
        val app = info.applicationInfo ?: error("no application info")
        val system = (app.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        return AppFacts(
            packageName = info.packageName,
            label = pm.getApplicationLabel(app).toString(),
            hasLauncher = pm.getLaunchIntentForPackage(info.packageName) != null,
            declaresConnectionService = info.packageName in connectionServices,
            requestedPermissions = info.requestedPermissions?.toList().orEmpty(),
            isSystem = system,
        )
    }

    /** The one-time seed at upgrade: packages behind this phone's existing `_voip-<Label>` recordings (design §4.1 rule 3). */
    private suspend fun seedOnce(context: Context, facts: List<AppFacts>) {
        if (VoipCallApps.seeded(context)) return
        val names = RecordingDatabase.get(context).recordingDao().voipNames()
        val labels = facts.groupBy({ it.label }, { it.packageName })
        VoipCallApps.saveSeed(context, VoipCallApps.seedPackages(names, labels))
    }
}
