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
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import com.baba.callvault.integrations.adb.BoundedName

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

    /** The start's reads (R1, R2, skip-watch, Record tap) and the identity job's: two slots, so a job read never makes R1 Busy (A1-4). */
    val START_SLOT = BoundedName.VOIP_CANDIDATES
    val JOB_SLOT = BoundedName.VOIP_CANDIDATES_JOB

    /** Test hook: the main-thread check (Robolectric runs tests on the main looper). */
    @Volatile internal var isMainThreadForTest: (() -> Boolean)? = null

    /** Once per app process: Telecom's dump format was not recognised (L3). */
    private val telFormatLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * [slot]: [START_SLOT] or [JOB_SLOT]; a busy slot is UNKNOWN (record). [gate]: this call's dump budget (A1-2); a read it
     * does not allow deep asks the recorder for the reflection pass only (no excluded uids, so nothing is forked) and reuses
     * the call's last deep mode and Telecom result, or NOT_READ (never a skip).
     */
    fun read(
        context: Context,
        service: IRecorderService?,
        readTelecom: Boolean = false,
        slot: BoundedName = START_SLOT,
        gate: DeepReadGate? = null,
    ): CallAppIdentity.Verdict {
        val excluded = AppPreferences(context).getVoipExcludedPackages()
        val pm = context.packageManager
        val onMain = isMainThreadForTest?.invoke() ?: (Looper.myLooper() == Looper.getMainLooper())
        if (onMain) {
            CallEndLog.record(context, SafeLine.of(VoipLines.IDR_MAIN_THREAD_REFUSED))
            return decide(null, pm, excluded)
        }
        if (service == null) return decide(null, pm, excluded)
        val deep = gate?.mayReadDeep() ?: true
        val excludedUids = if (!deep) IntArray(0) else excluded.mapNotNull { pkg -> runCatching { pm.getPackageUid(pkg, 0) }.getOrNull() }.toIntArray()
        val answer = when (val r = BoundedCall.run(slot, READ_CAP_MS, log = { AppLogger.w(TAG, it.render()) }) {
            service.voipCallCandidates(excludedUids, readTelecom)
        }) {
            is BoundedResult.Done -> r.value
            else -> null
        }
        val raw = CallCandidatesAnswer.parse(answer)
        val parsed = when {
            gate == null -> raw
            deep -> raw.also { gate.remember(it) }
            else -> gate.merge(raw)
        }
        if (parsed.telFormatMismatch && telFormatLogged.compareAndSet(false, true)) {
            CallEndLog.record(context, SafeLine.of(VoipLines.IDR_TEL_FORMAT_NOT_RECOGNISED))
        }
        return CallAppIdentity.decide(parsed, { uid -> uidApp(pm, uid) }, excluded)
    }

    /**
     * The normal-mode judge's one Telecom read (G03-C, design §4.1 R3-3): is there a live Telecom call, and whose. Off the main
     * thread only. TIMEOUT MEANING: a busy slot, a timeout, an old recorder or a format this build does not know is
     * [VoipNormalModePolicy.TelecomReading.Unread], which leads to a recording (the unknown never skips a detected call).
     */
    fun readTelecom(context: Context, service: IRecorderService?, slot: BoundedName = START_SLOT): VoipNormalModePolicy.TelecomReading =
        readTelecomGated(context, service, slot).first

    /** [readTelecom], and whether the host could not read its cheap Telecom gate (BabApps #579 round 4, D1: it then read the full dump). */
    fun readTelecomGated(context: Context, service: IRecorderService?, slot: BoundedName = START_SLOT): Pair<VoipNormalModePolicy.TelecomReading, Boolean> {
        val onMain = isMainThreadForTest?.invoke() ?: (Looper.myLooper() == Looper.getMainLooper())
        if (onMain) {
            CallEndLog.record(context, SafeLine.of(VoipLines.IDR_MAIN_THREAD_REFUSED))
            return VoipNormalModePolicy.TelecomReading.Unread to false
        }
        if (service == null) return VoipNormalModePolicy.TelecomReading.Unread to false
        val answer = when (val r = BoundedCall.run(slot, READ_CAP_MS, log = { AppLogger.w(TAG, it.render()) }) {
            service.voipCallCandidates(IntArray(0), true)
        }) {
            is BoundedResult.Done -> r.value
            else -> null
        }
        val parsed = CallCandidatesAnswer.parse(answer)
        return telecomReadingOf(parsed) to parsed.telGateUnread
    }

    /** D19 isolates the judge from both identity slots. Timeout means unread, never empty. */
    internal fun judgeTelecom(service: IRecorderService, modern: Boolean, fresh: Boolean): CallCandidatesAnswer.Parsed {
        val flags = com.baba.callvault.server.VoipJudgeRead.TELECOM or
            (if (fresh) com.baba.callvault.server.VoipJudgeRead.TELECOM_FRESH else 0)
        val result = BoundedCall.run(BoundedName.JUDGE_TELECOM, READ_CAP_MS, slot = VoipOwnersReader.slotOf(service),
            log = { AppLogger.w(TAG, it.render()) }) {
            if (modern) service.voipJudgeRead(flags) else service.voipCallCandidates(IntArray(0), true)
        }
        if ((result as? BoundedResult.Threw)?.error is android.os.DeadObjectException) throw result.error
        return CallCandidatesAnswer.parse((result as? BoundedResult.Done)?.value)
    }

    /** The reading a parsed answer gives: READ lists the owners of live calls, EMPTY is no call, anything else is unread. */
    internal fun telecomReadingOf(parsed: CallCandidatesAnswer.Parsed): VoipNormalModePolicy.TelecomReading = when (parsed.telState) {
        CallCandidatesAnswer.State.READ -> VoipNormalModePolicy.TelecomReading.Live(parsed.telPackages.toSet())
        CallCandidatesAnswer.State.EMPTY -> VoipNormalModePolicy.TelecomReading.Empty
        CallCandidatesAnswer.State.UNREAD, CallCandidatesAnswer.State.NOT_READ -> VoipNormalModePolicy.TelecomReading.Unread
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
