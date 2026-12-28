/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import android.content.Context
import android.os.ParcelFileDescriptor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.callwatch.CallWatchPolicy
import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallWatchLines
import java.io.File

/**
 * The app arms the recorder's watch (design 2026-12-10 §5.6): on every fresh recorder binder and on every write of a setting the policy
 * reads, always off the main thread, always through [CallWatchGate] (switch OFF or a recorder below level 5 → no call at all).
 */
object CallWatchArming {
    /** Words for the recorder's answer, so a log line never carries the raw text. */
    /** NOT_IN_PROTOCOL: a text outside the §5.9 answers (a newer recorder); never expected from a level-5 one. */
    enum class Answer { OK, LOCK_BUSY, REFUSED, NO_CALL, THREW, NOT_IN_PROTOCOL;
        companion object {
            fun of(s: String?): Answer = when {
                s == null -> NO_CALL
                s == "OK" -> OK
                s == "LOCK_BUSY" -> LOCK_BUSY
                s.startsWith("REFUSED:") -> REFUSED
                else -> NOT_IN_PROTOCOL
            }
        }
    }

    enum class Trigger { CONNECT, SETTING, SWITCH_ON }

    fun policyFrom(prefs: AppPreferences): CallWatchPolicy {
        val inRule = prefs.getIgnoreContactsModeIncoming() != AppPreferences.IgnoreContactsMode.NONE ||
            prefs.isIgnoreAnonymousIncomingEnabled() || prefs.isIgnoreCrossCountryIncomingEnabled()
        val outRule = prefs.getIgnoreContactsModeOutgoing() != AppPreferences.IgnoreContactsMode.NONE || prefs.isIgnoreCrossCountryOutgoingEnabled()
        val codec = AudioSettingResolver.codec(prefs.getAudioCodec()).value
        return CallWatchPolicy(
            recordingOn = prefs.getRecordingState().isRecordingAllowed && prefs.isCarrierRecordingEnabled(),
            autoIncoming = prefs.isAutoRecordIncomingEnabled(),
            autoOutgoing = prefs.isAutoRecordOutgoingEnabled(),
            fromAnswer = prefs.isRecordFromAnswerEnabled(),
            numberRuleIncoming = inRule,
            numberRuleOutgoing = outRule,
            source = AudioSettingResolver.source(prefs.getAudioSource(), android.os.Build.VERSION.SDK_INT).value.cliKey,
            codec = codec.cliKey,
            bitRate = prefs.getAudioBitRate().takeIf { it > 0 } ?: codec.defaultBitRate,
            stereo = prefs.getRecordStereo(),
        )
    }

    /**
     * On every fresh binder (RecorderConnection.onDaemonReady), for [svc], the recorder that was delivered (never read again from the holder: a replay may
     * run after a newer one was delivered, which has its own turn). Nothing at all while the switch is off.
     */
    fun onDaemonReady(context: Context, svc: IRecorderService) {
        if (!CallWatchSwitch.isOn(context)) return
        val app = context.applicationContext
        CallWatchPolicyWatch.install(app) // review C1: from now on every policy write re-arms (or disarms) the recorder
        // §5.7: the ENDED watch recordings are adopted first (judged, then published, deleted or held), then the spares are re-armed.
        // A session still live or ending when the app came back is adopted by the bounded post-call tries (emulator journey 2026-12-10).
        // BabApps #562 round 3 (F8): the adoption is NOT held to the held-recorder check the arm below has. When a replay reaches here and [svc] has been
        // replaced since, adopting [svc]'s ENDED sessions is intended: they are recordings of calls that already happened, and the newer recorder's own
        // delivery does not know them. Only the arm (live state) belongs to the held recorder alone.
        Thread({
            CallWatchAdoption.run(app, svc); armUntilLockFree(app, svc); CallWatchDecisions.adoptAfterCall(app, svc)
        }, "cv-callwatch-arm").start()
    }

    /**
     * OP12 2026-12-10: right after an update the retiring recorder can still hold the watch lock when the new one is first armed
     * (CW_LOCK busy), and nothing armed it again, so the watch stayed off until the next connect. The kernel frees the lock when the
     * old recorder dies, so the arm is tried again with growing pauses (about 1 min in all) while this recorder is still the one held.
     */
    internal fun armUntilLockFree(
        context: Context, svc: IRecorderService,
        held: () -> IRecorderService? = { RecorderConnection.service },
        sleep: (Long) -> Unit = { Thread.sleep(it) },
    ): Answer {
        // A replay can come after a newer recorder was delivered: the first arm is held to the same check as the retries.
        if (held()?.asBinder() !== svc.asBinder()) return Answer.NO_CALL
        var answer = arm(context, svc, Trigger.CONNECT)
        for (pause in LOCK_RETRY_PAUSES_MS) {
            if (answer != Answer.LOCK_BUSY) return answer
            sleep(pause)
            if (held()?.asBinder() !== svc.asBinder()) return answer // another recorder now: its own connect arms it
            answer = arm(context, svc, Trigger.CONNECT)
        }
        return answer
    }

    private val LOCK_RETRY_PAUSES_MS = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000)

    /** Arms with the current policy (recording off → disarm). Blocking: call off the main thread. */
    fun arm(context: Context, svc: IRecorderService, trigger: Trigger): Answer {
        val gate = CallWatchGate.forService(context, svc)
        val prefs = AppPreferences(context)
        val policy = policyFrom(prefs)
        if (!policy.recordingOn) {
            disarm(context, svc, DisarmWhy.RECORDING_OFF)
            return Answer.OK
        }
        val spares = try { CallWatchSpares.open(context) } catch (e: Exception) {
            log(context, SafeLine.of(CallWatchLines.CW_ARM_FAILED, Arg.cls(e)))
            return Answer.THREW
        }
        val answer = try {
            Answer.of(gate.ask(svc) { it.armCallWatch(spares.toTypedArray(), policy.encode()) })
        } catch (e: Exception) {
            log(context, SafeLine.of(CallWatchLines.CW_ARM_FAILED, Arg.cls(e)))
            Answer.THREW
        } finally {
            spares.forEach { runCatching { it.close() } }
        }
        log(context, SafeLine.of(CallWatchLines.CW_ARM, Arg.code(answer), Arg.count(spares.size / CallWatchSpares.FDS_PER_SPARE), Arg.code(trigger)))
        return answer
    }

    /**
     * The disarm is sent whatever the switch says now (turning the switch off is exactly when it must go out), but only to a level-5
     * recorder: an older one has no such slot.
     */
    fun disarm(context: Context, svc: IRecorderService, why: DisarmWhy): Answer {
        val answer = try {
            Answer.of(levelGate(svc).ask(svc) { it.disarmCallWatch(why.wire) })
        } catch (e: Exception) { Answer.THREW }
        log(context, SafeLine.of(CallWatchLines.CW_DISARM, Arg.code(why), Arg.code(answer)))
        return answer
    }

    /** The build's kill switch and the recorder's level, without the user's switch: for the steps that must run as it turns off. */
    fun levelGate(svc: IRecorderService) =
        CallWatchGate(switchOn = { com.baba.callvault.BuildConfig.CALL_WATCH }, level = { com.baba.callvault.server.RecorderApiLevel.of(svc) {} })

    enum class DisarmWhy(val wire: String) { SWITCH_OFF("switch_off"), RECORDING_OFF("recording_off"), UPDATE("update") }

    private fun log(context: Context, line: SafeLine) = runCatching { CallEndLog.record(context, line) }
}

/**
 * The spare files (design §5.6): `files/callwatch/spare/<id>.{audio,journal,facts}`, two spares, handed to the recorder as fds (audio,
 * journal, facts per spare, in that order). Neither the rescue worker nor the staging sweeps list this folder.
 */
object CallWatchSpares {
    const val COUNT = 2
    const val FDS_PER_SPARE = 3
    private val PARTS = listOf("audio", "journal", "facts")

    fun dir(context: Context) = File(context.filesDir, "callwatch/spare")

    /** Opens (creating when missing) [COUNT] spares; the caller closes every fd after the call. */
    fun open(context: Context): List<ParcelFileDescriptor> {
        val d = dir(context).apply { mkdirs() }
        // Only a spare with no audio is handed out again: one with audio is a recording not adopted yet (an earlier recorder's), kept
        // for adoption or rescue and never written over.
        val ids = d.listFiles().orEmpty().map { it.name.substringBefore('.') }.distinct().sorted()
            .filter { File(d, "$it.audio").length() == 0L }.take(COUNT).toMutableList()
        while (ids.size < COUNT) ids += java.lang.Long.toHexString(java.security.SecureRandom().nextLong())
        val out = mutableListOf<ParcelFileDescriptor>()
        try {
            ids.forEach { id ->
                // The recorder names the spare by the id at the head of its facts file (CallWatchSpareSet.readId).
                File(d, "$id.facts").takeIf { it.length() == 0L }?.writeText("v=1;id=$id\n")
                writePreamble(File(d, "$id.journal"))?.let { e ->
                    runCatching { CallEndLog.record(context, SafeLine.of(CallWatchLines.CW_JOURNAL_PREAMBLE_FAILED, Arg.cls(e))) }
                }
                PARTS.forEach { part ->
                    // Never O_APPEND: phones refuse an append-mode fd sent to the shell recorder (OP12 2026-12-10: the arm failed with
                    // BR_FAILED_REPLY EPERM; #561 Samsung, the same). The journal is opened read-write and positioned at its end, so the
                    // recorder's records (written at the shared file offset) still follow the preamble and never overwrite it.
                    val pfd = ParcelFileDescriptor.open(File(d, "$id.$part"), ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE)
                    if (part == "journal") {
                        try {
                            // Moves the fd's shared offset to the end. The channel is not closed here (closing it could close the fd before
                            // it is sent); the app closes its copy of every spare fd right after the arm (finally below), which is safe.
                            val end = File(d, "$id.$part").length()
                            java.io.FileOutputStream(pfd.fileDescriptor).channel.position(end)
                        } catch (e: java.io.IOException) {
                            runCatching { pfd.close() }
                            throw e
                        }
                    }
                    out += pfd
                }
            }
        } catch (e: Exception) {
            out.forEach { runCatching { it.close() } }
            throw e
        }
        return out
    }

    /**
     * Fix round 2 N2: the AAC journal's preamble (boot count, creation time) is the app's to write (AacJournal); without it a rescued
     * journal is unusable. Written fresh at every arm while the journal holds no records yet (at most the preamble), so its boot count is
     * this boot's; a journal with records belongs to a recording and is never touched. A failure leaves the spare without a usable journal,
     * which costs only the repair of a recorder death mid-call.
     */
    internal fun writePreamble(journal: File): Throwable? {
        if (journal.length() > com.baba.callvault.media.journal.AacJournal.PREAMBLE_BYTES) return null
        return runCatching {
            java.io.RandomAccessFile(journal, "rw").use { f ->
                f.seek(0)
                f.write(com.baba.callvault.media.journal.AacJournal.preamble(
                    com.baba.callvault.system.storage.repair.CaptureClock.cachedBootCount() ?: -1,
                    com.baba.callvault.system.storage.repair.CaptureClock.elapsedMs(),
                ))
            }
        }.exceptionOrNull()
    }
}
