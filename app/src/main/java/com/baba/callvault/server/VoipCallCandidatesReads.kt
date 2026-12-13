/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.integrations.adb.BoundedName

/**
 * [VoipCallCandidates.Reads] on the phone, in the recorder (uid 2000): hidden audio-service getters by reflection and two
 * fixed dumps, each bounded for real ([BoundedCall], one call per name in flight, so a hung read is never piled up).
 *
 * The recorder sees uids in the configurations only when it holds MODIFY_AUDIO_ROUTING (AOSP:
 * AudioService.getActiveRecordingConfigurations passes `isPrivileged` to RecordingActivityMonitor, which anonymises
 * otherwise). E0 (2026-11-26) measured it absent for shell on SDK 30 and 31: the uids then read -1, which
 * [VoipCallCandidates] turns into UNREAD. Decided from the live read, never from SDK_INT.
 */
internal object VoipCallCandidatesReads : VoipCallCandidates.Reads {

    private const val TAG = "CV:VoipCandidates"
    private const val SHELL = "/system/bin/sh"
    private const val USAGE_VOICE_COMMUNICATION = 2

    /** The bound of [callAppCaptures]; a timeout is unread, and the caller's dump answers as before. */
    private const val CALLAPP_CAPS_CAP_MS = 300L

    fun answer(excludedUids: Set<Int>, readTelecom: Boolean, hostUid: Int): String =
        runCatching {
            VoipCallCandidates.collect(excludedUids, readTelecom, hostUid, this, DebugFaults.candidateFaults(DebugFaults.current()), modeMemo, telecomCache)
        }.onFailure { AppLogger.w(TAG, "candidates read failed: ${it.javaClass.simpleName}") }
            // Never empty, so the app cannot mistake a failure here for an old recorder's stub: every source unread.
            .getOrDefault(UNREAD_ANSWER)

    /**
     * The normal-mode judge's read (BabApps #579, `voipJudgeRead`): the live lists with nothing excluded, plus what [flags] ask for
     * ([VoipJudgeRead]). Never throws: any failure answers every source unread, never an empty reply an old recorder could give.
     */
    fun judgeAnswer(flags: Int, hostUid: Int): String =
        runCatching { VoipJudgeRead.compose(flags, hostUid, this, DebugFaults.candidateFaults(DebugFaults.current()), recordOps, audioEpoch) }
            .onFailure { AppLogger.w(TAG, "judge read failed: ${it.javaClass.simpleName}") }
            .getOrDefault(UNREAD_ANSWER)

    /** The running RECORD_AUDIO holders for the judge's recorder check (BabApps #579 D17): one per host, push or poll. */
    private val recordOps = RecordOps(AppOpsRecordSource()) { nowMs() }

    /** The audioserver life this host's answers come from (BabApps #579 D21). */
    private val audioEpoch = AudioServerEpoch()

    private const val UNREAD_ANSWER = "v1;cap=unread;play=unread;mode=unread;tel=unread;filtered=0;ms=0"

    /** The mode owner read from the dump, kept for one VoIP call: [endCall] (and the next call's start) clears it (BabApps #545 S1-M3). */
    private val modeMemo = VoipCallCandidates.ModeMemo()

    /** The judge's last Telecom dump, reused for 10 s while Telecom's gate says a call is up (BabApps #579 round 4, D1). */
    private val telecomCache = VoipCallCandidates.TelecomCache()

    /** A VoIP call starts or ends: the mode owner of the last one answers for nothing. */
    fun endCall() = modeMemo.clear()

    override fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()

    override fun reflect(capMs: Long): VoipCallCandidates.Reflected? =
        (BoundedCall.run(BoundedName.CAND_REFLECT, capMs, log = { AppLogger.d(TAG, it.render()) }) { reflectNow() } as? BoundedResult.Done)?.value

    override fun audioDump(capMs: Long): String? =
        (BoundedCall.run(BoundedName.CAND_AUDIO, capMs, log = { AppLogger.d(TAG, it.render()) }) {
            BoundedProcess.runText(arrayOf(SHELL, "-c", "dumpsys audio"), capMs, TAG)
        } as? BoundedResult.Done)?.value

    override fun telecomDump(capMs: Long): String? =
        (BoundedCall.run(BoundedName.CAND_TELECOM, capMs, log = { AppLogger.d(TAG, it.render()) }) {
            BoundedProcess.runText(arrayOf(SHELL, "-c", "dumpsys telecom"), capMs, TAG)
        } as? BoundedResult.Done)?.value

    /** Telecom's `isInCall`, in-process and bounded (D1): null = unreadable. The service is looked up per call, so a restarted Telecom is found. */
    override fun telecomInCall(capMs: Long): Boolean? =
        (BoundedCall.run(BoundedName.CAND_TEL_GATE, capMs, log = { AppLogger.d(TAG, it.render()) }) {
            com.baba.callvault.server.callwatch.CarrierSignals.inCall(AppStartBinderSender.telecomService())
        } as? BoundedResult.Done)?.value

    /** Telecom's `isInManagedCall` as the shell (BabApps #579 D6), under the gate's own name: read only after the gate answered, never beside it. */
    override fun telecomManaged(capMs: Long): Boolean? =
        (BoundedCall.run(BoundedName.CAND_TEL_GATE, capMs, log = { AppLogger.d(TAG, it.render()) }) {
            com.baba.callvault.server.callwatch.CarrierSignals.managedUp(AppStartBinderSender.telecomService())
        } as? BoundedResult.Done)?.value

    /**
     * Whether another app captures right now, for the mic re-take gate (G03 §5.3, #390): the audio service's live recording
     * configurations, bounded by [capMs]. TIMEOUT MEANING: unread, which never allows a re-take. A debug build may be told to
     * answer for the call app instead ([fault], the `voip_callapp_capture` hook).
     */
    fun otherCaptures(capMs: Long, fault: String? = null, callUid: Int? = null): OtherCaptures.Reading {
        OtherCaptures.fromFault(fault)?.let { return it }
        val captures = (BoundedCall.run(BoundedName.RETAKE_CAPTURES, capMs, log = { AppLogger.d(TAG, it.render()) }) {
            audioService()?.let(::captures)
        } as? BoundedResult.Done)?.value
        return OtherCaptures.read(captures, android.os.Process.myUid(), callUid)
    }

    private fun reflectNow(): VoipCallCandidates.Reflected {
        val service = audioService()
        val captures = runCatching { service?.let(::captures) }.getOrNull()
        val players = runCatching { service?.let(::players) }.getOrNull()
        // AOSP's IAudioService has no getModeOwnerUid (main, checked 2026-11-27); an OEM build might. Looked for ONCE per process,
        // "absent" cached (A1-2); absent = not read, and the dump answers when a skip is possible.
        val mode = runCatching { modeOwnerMethod.get()?.invoke(service) as? Int }.getOrNull()
        return VoipCallCandidates.Reflected(captures, players, mode)
    }

    private val modeOwnerMethod = ResolveOnce { Class.forName("android.media.IAudioService").getMethod("getModeOwnerUid") }

    /** A system service's binder by name (the same hidden ServiceManager lookup [audioService] makes); null when there is none. For the accessibility and audio-policy watches (BabApps #545 S1-H3); [method] `checkService` never waits (BabApps #579 D21). */
    internal fun serviceBinder(name: String, method: String = "getService"): android.os.IBinder? =
        Class.forName("android.os.ServiceManager").getMethod(method, String::class.java).invoke(null, name) as? android.os.IBinder

    private fun audioService(): Any? {
        val binder = serviceBinder("audio") ?: return null
        return Class.forName("android.media.IAudioService\$Stub")
            .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder)
    }

    /**
     * The live recording configurations. [deviceForUid] >= 0 also reads the capture's routed device, for THAT uid only: `getAudioDevice()` goes to
     * audioserver (listAudioPatches + the static port cache lock), so the shared read (re-take gate 100 ms, guard read, call-app identification,
     * stale-hold check) never asks for it (BabApps #523 round 3, N1).
     */
    internal fun captures(service: Any, deviceForUid: Int = -1): List<VoipCallCandidates.RawCap>? {
        val list = service.javaClass.getMethod("getActiveRecordingConfigurations").invoke(service) as? List<*> ?: return null
        return list.filterNotNull().map { c ->
            val uid = c.javaClass.getMethod("getClientUid").invoke(c) as? Int ?: -1
            val source = c.javaClass.getMethod("getClientAudioSource").invoke(c) as? Int ?: -1
            val silenced = runCatching { c.javaClass.getMethod("isClientSilenced").invoke(c) as? Boolean }.getOrNull()
            val active = runCatching { c.javaClass.getMethod("isClientActive").invoke(c) as? Boolean }.getOrNull()
            noteActiveFlag(c, active)
            if (deviceForUid < 0 || uid != deviceForUid) return@map VoipCallCandidates.RawCap(uid, source, silenced, active)
            // BabApps #523: the call app's capture device (null when the platform does not tell).
            val device = runCatching { c.javaClass.getMethod("getAudioDevice").invoke(c) }.getOrNull()
            val deviceType = runCatching { device?.javaClass?.getMethod("getType")?.invoke(device) as? Int }.getOrNull()
            val deviceAddress = if (deviceType == 15) runCatching { device?.javaClass?.getMethod("getAddress")?.invoke(device) as? String }.getOrNull() else null
            VoipCallCandidates.RawCap(uid, source, silenced, active, deviceType, deviceAddress)
        }
    }

    /**
     * The call app's own captures WITH their routed device, for the guard's route line only: one bounded read on the guard worker, under its own name
     * so a slow one can never make the re-take gate's read [BoundedResult.Busy]. Null = unread (said nowhere, never guessed).
     */
    fun callAppDevice(uid: Int, capMs: Long): List<VoipCallCandidates.RawCap>? =
        if (uid < 0) null
        else (BoundedCall.run(BoundedName.CALLAPP_DEVICE, capMs, log = { AppLogger.d(TAG, it.render()) }) { audioService()?.let { captures(it, uid) } } as? BoundedResult.Done)?.value

    /**
     * The live recording configurations for the carrier call's "who else is recording" read (BabApps #545 S2-H6), 6 s in, with the packages of each
     * other app's uid looked up INSIDE the same bound. Its OWN bounded name, so a slow read can never make the re-take gate's [liveCaptures] read Busy.
     * The result says why it gave nothing (Busy, TimedOut, Threw, NoValue), so the always-on log can.
     */
    fun otherAppCaptures(capMs: Long, packagesForUid: (Int) -> Array<String>?): BoundedResult<List<OtherRecordersLive.Seen>?> =
        BoundedCall.run(BoundedName.OTHER_RECORDERS_LIVE, capMs, log = { AppLogger.d(TAG, it.render()) }) {
            audioService()?.let(::captures)?.map { c ->
                val needsName = c.uid >= 10_000 && c.source != VoipCallCandidates.SOURCE_HOTWORD
                OtherRecordersLive.Seen(c, if (needsName) runCatching { packagesForUid(c.uid) }.getOrNull() else null)
            }
        }

    /**
     * The recording configurations for the call app's silenced flag after a re-take and for the stale-mute probe (BabApps #545 S1-M4): bounded, in-process,
     * under its own name so a slow read can never make the guard's read busy. Null = unread: the caller then takes the dump, as before.
     */
    fun callAppCaptures(capMs: Long = CALLAPP_CAPS_CAP_MS): List<VoipCallCandidates.RawCap>? =
        (BoundedCall.run(BoundedName.CALLAPP_SILENCE, capMs, log = { AppLogger.d(TAG, it.render()) }) { audioService()?.let(::captures) } as? BoundedResult.Done)?.value

    /**
     * The audio session ids of every recording the audio service lists, for the release proof's "is it still listed" look between dump passes (BabApps #545
     * S1-M6). Bounded, in-process; null = unread (the proof then takes its dumps at its normal pace). Used after a call, never beside a guard read.
     */
    fun recordingSessionIds(capMs: Long): Set<Int>? =
        (BoundedCall.run(BoundedName.PROOF_SESSIONS, capMs, log = { AppLogger.d(TAG, it.render()) }) {
            val service = audioService() ?: return@run null
            val list = service.javaClass.getMethod("getActiveRecordingConfigurations").invoke(service) as? List<*> ?: return@run null
            val ids = list.filterNotNull().map { c -> c.javaClass.getMethod("getClientAudioSessionId").invoke(c) as? Int ?: return@run null }
            ids.toSet()
        } as? BoundedResult.Done)?.value

    /** The live recording configurations, bounded by [capMs]; null when they could not be read (timed out, busy or threw). In-process: no fork. */
    fun liveCaptures(capMs: Long): List<VoipCallCandidates.RawCap>? {
        val r = BoundedCall.run(BoundedName.RETAKE_CAPTURES, capMs, log = { AppLogger.d(TAG, it.render()) }) { audioService()?.let(::captures) }
        liveFailure.set(if (r is BoundedResult.Done) null else whyUnread(r))
        return (r as? BoundedResult.Done)?.value
    }

    private val liveFailure = ThreadLocal<A11yWord?>()

    /**
     * Why the last [liveCaptures] CALLED BY THIS THREAD gave nothing; null when it read. Per thread, so the guard's worker is told about its own read and never about
     * the feeder's or the service start's. Said by the guard (BabApps #523b), never acted on.
     */
    fun lastLiveFailure(): A11yWord? = liveFailure.get()

    /** Clears this thread's answer; called before the guard's read so a read that never reached [liveCaptures] cannot leave an older word. */
    fun clearLiveFailure() = liveFailure.remove()

    /** The word for a bounded read that gave no list. */
    internal fun whyUnread(r: BoundedResult<*>): A11yWord = when (r) {
        BoundedResult.Busy -> A11yWord.CAPS_BUSY
        BoundedResult.TimedOut -> A11yWord.CAPS_TIMED_OUT
        is BoundedResult.Threw -> A11yWord.CAPS_THREW
        else -> A11yWord.CAPS_NO_VALUE
    }

    private val activeFlagNoted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Said once per daemon: whether this platform tells a paused capture apart. AOSP's `AudioRecordingConfiguration` (main, checked 2026-12-06) has no
     * `isClientActive`: `getActiveRecordingConfigurations` lists started clients only, so the paused-capture filter is inert there and the call-app uid
     * is what narrows a reading. An OEM build that has the method makes the filter work.
     */
    private fun noteActiveFlag(config: Any, active: Boolean?) {
        if (!activeFlagNoted.compareAndSet(false, true)) return
        AppLogger.i(TAG, "recording configuration isClientActive: ${if (active != null) "present" else "absent (paused captures are not told apart)"}")
    }

    private fun players(service: Any): List<Int>? {
        val list = service.javaClass.getMethod("getActivePlaybackConfigurations").invoke(service) as? List<*> ?: return null
        return list.filterNotNull().mapNotNull { c ->
            val attrs = runCatching { c.javaClass.getMethod("getAudioAttributes").invoke(c) }.getOrNull()
            val usage = runCatching { attrs?.javaClass?.getMethod("getUsage")?.invoke(attrs) as? Int }.getOrNull()
            if (usage != USAGE_VOICE_COMMUNICATION) return@mapNotNull null
            val active = runCatching { c.javaClass.getMethod("isActive").invoke(c) as? Boolean }.getOrNull() ?: true
            if (!active) return@mapNotNull null
            c.javaClass.getMethod("getClientUid").invoke(c) as? Int ?: -1
        }
    }
}
