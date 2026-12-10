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

    /** On every fresh binder (RecorderConnection.onDaemonReady). Nothing at all while the switch is off. */
    fun onDaemonReady(context: Context) {
        if (!CallWatchSwitch.isOn(context)) return
        val svc = RecorderConnection.service ?: return
        Thread({ arm(context.applicationContext, svc, Trigger.CONNECT) }, "cv-callwatch-arm").start()
    }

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
            Answer.of(CallWatchGate(switchOn = { com.baba.callvault.BuildConfig.CALL_WATCH }, level = { com.baba.callvault.server.RecorderApiLevel.of(svc) {} })
                .ask(svc) { it.disarmCallWatch(why.wire) })
        } catch (e: Exception) { Answer.THREW }
        log(context, SafeLine.of(CallWatchLines.CW_DISARM, Arg.code(why), Arg.code(answer)))
        return answer
    }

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
        val ids = d.listFiles().orEmpty().map { it.name.substringBefore('.') }.distinct().sorted().take(COUNT).toMutableList()
        while (ids.size < COUNT) ids += java.lang.Long.toHexString(java.security.SecureRandom().nextLong())
        val out = mutableListOf<ParcelFileDescriptor>()
        try {
            ids.forEach { id ->
                PARTS.forEach { part ->
                    out += ParcelFileDescriptor.open(File(d, "$id.$part"), ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE)
                }
            }
        } catch (e: Exception) {
            out.forEach { runCatching { it.close() } }
            throw e
        }
        return out
    }
}
