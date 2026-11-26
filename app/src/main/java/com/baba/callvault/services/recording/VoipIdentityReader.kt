/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Looper
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.services.recording.CallAppIdentity.UidApp
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger

/**
 * One identity read of the app call in progress (G03-A, BabApps #450 / #433 §2.2, §2.5): the recorder's candidates, the
 * packages behind each uid, and [CallAppIdentity]'s verdict.
 *
 * Off the main thread and outside the coordinator's lock, always: the binder call is bounded to [READ_CAP_MS]. TIMEOUT
 * MEANING: no answer, so every source is UNREAD and the verdict is UNKNOWN, which records and never skips. The same for
 * no recorder, a busy slot, a throw, and an old recorder's empty reply. A call on the main thread is refused the same way
 * and logged, so a wrong caller costs a label, never a frozen screen.
 */
internal object VoipIdentityReader {

    private const val TAG = "CV:VoipIdentity"

    /** The app's cap on the whole read; the recorder keeps its own work under 750 ms of it. */
    const val READ_CAP_MS = 1_000L

    /** Test hook: the main-thread check (Robolectric runs tests on the main looper). */
    @Volatile internal var isMainThreadForTest: (() -> Boolean)? = null

    /** Once per app process: Telecom's dump format was not recognised (L3). */
    private val telFormatLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    fun read(context: Context, service: IRecorderService?, readTelecom: Boolean = false): CallAppIdentity.Verdict {
        val excluded = AppPreferences(context).getVoipExcludedPackages()
        val pm = context.packageManager
        val onMain = isMainThreadForTest?.invoke() ?: (Looper.myLooper() == Looper.getMainLooper())
        if (onMain) {
            CallEndLog.record(context, "app call identity: a read was asked for on the main thread; refused, treated as unknown (recorded)")
            return decide(null, pm, excluded)
        }
        if (service == null) return decide(null, pm, excluded)
        val excludedUids = excluded.mapNotNull { pkg -> runCatching { pm.getPackageUid(pkg, 0) }.getOrNull() }.toIntArray()
        val answer = when (val r = BoundedCall.run("voip-candidates", READ_CAP_MS, log = { AppLogger.w(TAG, it) }) {
            service.voipCallCandidates(excludedUids, readTelecom)
        }) {
            is BoundedResult.Done -> r.value
            else -> null
        }
        val parsed = CallCandidatesAnswer.parse(answer)
        if (parsed.telFormatMismatch && telFormatLogged.compareAndSet(false, true)) {
            CallEndLog.record(context, "tel: dump format not recognised; Telecom is read as unread (it can only remove a skip)")
        }
        return CallAppIdentity.decide(parsed, { uid -> uidApp(pm, uid) }, excluded)
    }

    private fun decide(answer: String?, pm: PackageManager, excluded: Set<String>): CallAppIdentity.Verdict =
        CallAppIdentity.decide(CallCandidatesAnswer.parse(answer), { uid -> uidApp(pm, uid) }, excluded)

    /** What a uid is: a calling app's launchable package, a platform component, or nothing visible (BabApps item 103). */
    fun uidApp(pm: PackageManager, uid: Int): UidApp {
        val facts = runCatching { pm.getPackagesForUid(uid) }.getOrNull().orEmpty().map { name ->
            val system = runCatching {
                (pm.getApplicationInfo(name, 0).flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            }.getOrDefault(false)
            VoipCallAppFilter.PackageFacts(name, system, runCatching { pm.getLaunchIntentForPackage(name) != null }.getOrDefault(false))
        }
        if (facts.isEmpty()) return UidApp.Unknown
        if (!VoipCallAppFilter.isCallApp(facts)) return UidApp.NotCallApp
        return UidApp.Pkg((facts.firstOrNull { it.hasLauncher } ?: facts.first()).name)
    }
}
