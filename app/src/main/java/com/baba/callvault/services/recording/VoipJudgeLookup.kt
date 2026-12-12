/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.os.IBinder
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import java.lang.ref.WeakReference

/**
 * What the normal-mode judge's owners lookup does off the main thread (BabApps #579), kept out of [VoipCallDetector]: read who owns the
 * call-voice audio ([VoipOwnersReader]), map the uids to packages, and read the evidence a verdict needs.
 */
internal object VoipJudgeLookup {

    /** What the lookup behind a judge was, and who owned what in its answer: the slow pacer tells a changed answer from an unchanged one by it. */
    class LookupNote(val kind: VoipNormalModePolicy.LookupKind, val players: Set<String>, val recorders: Set<String>) {
        fun answerKey(failure: VoipNormalModePolicy.JudgeFailure?, verdict: VoipNormalModePolicy.Verdict?): String =
            "$failure|$verdict|${players.sorted()}|${recorders.sorted()}"

        companion object {
            /** No lookup ran: the host is not connected, or another lookup was running. */
            val NONE = LookupNote(VoipNormalModePolicy.LookupKind.NONE, emptySet(), emptySet())
        }
    }

    /** One finished lookup. [owners] null = no answer. */
    class Answer(
        val read: VoipOwnersReader.Result,
        val players: Set<String>,
        val recorders: Set<String>,
        val evidence: VoipNormalModeEvidence?,
    ) {
        val owners: VoipNormalModePolicy.Owners? get() = read.owners

        val note: LookupNote
            get() = LookupNote(
                when {
                    owners == null -> if (read.binderThrew) VoipNormalModePolicy.LookupKind.BINDER_THREW else VoipNormalModePolicy.LookupKind.DUMP
                    read.source == VoipOwnersReader.Source.Live -> VoipNormalModePolicy.LookupKind.LIVE
                    else -> VoipNormalModePolicy.LookupKind.DUMP
                },
                players, recorders,
            )

        /** The owners line for the always-on log; "owners unknown" when nothing answered. */
        fun line(): SafeLine = owners?.let {
            VoipNormalModePolicy.ownersLine(it, players, recorders, evidence?.standing ?: VoipNormalModeEvidence.NO_STANDING)
        } ?: SafeLine.of(VoipLines.DET_OWNERS_UNKNOWN)
    }

    /**
     * Runs on the judge's own thread, never the main thread. The live lists first, the dump when they are unread or the binder is already
     * known to be ([rememberedWhy]). A dump's own papering of a missing recording line (a ROM that words it differently) is for the dump only.
     */
    fun lookup(context: Context, service: IRecorderService, rememberedWhy: VoipLiveOwners.Why?, appSeesVoiceRecording: Boolean, callWasActive: Boolean): Answer {
        val read = VoipOwnersReader.read(service, skipLive = rememberedWhy != null, rememberedWhy = rememberedWhy ?: VoipLiveOwners.Why.UNKNOWN_ANSWER)
        val pm = context.packageManager
        val packagesFor = { uid: Int -> runCatching { pm.getPackagesForUid(uid) }.getOrNull().orEmpty().toList() }
        val owners = read.owners
        val players = owners?.let { VoipNormalModePolicy.voicePlayerPackages(it, packagesFor) }.orEmpty()
        val recorders = owners?.let {
            if (read.source == VoipOwnersReader.Source.Live) VoipNormalModePolicy.voiceRecorderPackages(it, packagesFor)
            else VoipNormalModePolicy.recorderPackagesOrPlayers(it, packagesFor, appSeesVoiceRecording, players)
        }.orEmpty()
        // G03-C: who may start, and (only when needed) Telecom's word, both read here, never on the main thread.
        val evidence = if (owners == null) null else VoipNormalModeEvidence.read(context, pm, players, recorders, true, service, callWasActive)
        return Answer(read, players, recorders, evidence)
    }

    /** The recorder binders whose live lists could not be read, and why. Main thread only. Weak, so a dead binder is not kept. */
    class LiveUnreadMemory {
        private var known: Pair<WeakReference<IBinder>, VoipLiveOwners.Why>? = null

        /** Why [service]'s binder was found unable to answer earlier; null for a binder not seen unread (a new binder is asked again). */
        fun whyFor(service: IRecorderService): VoipLiveOwners.Why? {
            val k = known ?: return null
            val binder = runCatching { service.asBinder() }.getOrNull()
            return if (binder != null && k.first.get() === binder) k.second else null
        }

        /** Keeps [service]'s binder as unread when the lookup said it cannot answer ([VoipOwnersReader.Result.rememberUnread]). */
        fun note(service: IRecorderService, read: VoipOwnersReader.Result) {
            val source = read.source as? VoipOwnersReader.Source.Dump ?: return
            if (!read.rememberUnread) return
            known = runCatching { WeakReference(service.asBinder()) to source.why }.getOrNull()
        }
    }

    /** The judge's last word for the always-on line: the failure or the verdict, as the lower-case words the line always had; "?" for neither. */
    fun whyLine(failure: VoipNormalModePolicy.JudgeFailure?, verdict: VoipNormalModePolicy.Verdict?): SafeLine = SafeLine.of(
        when {
            failure != null -> when (failure) {
                VoipNormalModePolicy.JudgeFailure.LOOKUP_BUSY -> VoipLines.DET_WHY_LOOKUP_BUSY
                VoipNormalModePolicy.JudgeFailure.HOST_NOT_CONNECTED -> VoipLines.DET_WHY_HOST_NOT_CONNECTED
                VoipNormalModePolicy.JudgeFailure.NO_ANSWER -> VoipLines.DET_WHY_NO_ANSWER
            }
            verdict != null -> when (verdict) {
                VoipNormalModePolicy.Verdict.START -> VoipLines.DET_WHY_START
                VoipNormalModePolicy.Verdict.NOT_YET -> VoipLines.DET_WHY_NOT_YET
                VoipNormalModePolicy.Verdict.MODE_IS_NOT_NORMAL -> VoipLines.DET_WHY_MODE_IS_NOT_NORMAL
                VoipNormalModePolicy.Verdict.CARRIER_CALL -> VoipLines.DET_WHY_CARRIER_CALL
                VoipNormalModePolicy.Verdict.CALL_ALREADY_ACTIVE -> VoipLines.DET_WHY_CALL_ALREADY_ACTIVE
                VoipNormalModePolicy.Verdict.NO_VOICE_PLAYER -> VoipLines.DET_WHY_NO_VOICE_PLAYER
                VoipNormalModePolicy.Verdict.NO_VOICE_RECORDING -> VoipLines.DET_WHY_NO_VOICE_RECORDING
                VoipNormalModePolicy.Verdict.NOT_ON_ALLOW_LIST -> VoipLines.DET_WHY_NOT_ON_ALLOW_LIST
                VoipNormalModePolicy.Verdict.NO_TELECOM_CALL -> VoipLines.DET_WHY_NO_TELECOM_CALL
            }
            else -> VoipLines.DET_WHY_NONE
        },
    )
}
