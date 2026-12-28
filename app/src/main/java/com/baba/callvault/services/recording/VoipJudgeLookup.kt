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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger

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
        val contextOnly: Boolean = false,
        val complete: Boolean = true,
    ) {
        val owners: VoipNormalModePolicy.Owners? get() = read.owners

        /** The judge started on time but its dump waits for the floor (round 4): not an answer, not a failure. */
        val dumpDeferred: Boolean get() = read.dump == VoipOwnersReader.DumpOutcome.DEFERRED

        val note: LookupNote
            get() = LookupNote(
                when {
                    contextOnly -> VoipNormalModePolicy.LookupKind.CONTEXT
                    owners != null && read.source == VoipOwnersReader.Source.Live -> VoipNormalModePolicy.LookupKind.LIVE
                    owners != null -> VoipNormalModePolicy.LookupKind.DUMP
                    dumpDeferred -> VoipNormalModePolicy.LookupKind.NONE                // no dump ran: it waits for the floor
                    read.binderThrew -> VoipNormalModePolicy.LookupKind.BINDER_THREW   // no dump ran
                    else -> VoipNormalModePolicy.LookupKind.DUMP_NO_ANSWER             // the dump ran (or its slot was taken) and gave nothing
                },
                players, recorders,
            )

        /** The owners line for the always-on log; "owners unknown" when nothing answered. */
        fun line(): SafeLine {
            val base = owners?.let {
                VoipNormalModePolicy.ownersLine(it, players, recorders, evidence?.standing ?: VoipNormalModeEvidence.NO_STANDING)
            } ?: return SafeLine.of(VoipLines.DET_OWNERS_UNKNOWN)
            // A live answer with no voice player or no voice recording that left owners out says how many: the one place a platform-uid owner shows.
            val excluded = read.excluded ?: 0
            return if (excluded > 0 && (players.isEmpty() || recorders.isEmpty())) {
                SafeLine.of(VoipLines.DET_OWNERS_LIVE_EXCLUDED, Arg.line(base), Arg.count(excluded))
            } else base
        }
    }

    /**
     * Runs on the judge's own thread, never the main thread. The live lists first, the dump when they are unread or the binder is already
     * known to be ([rememberedWhy]). A dump's own papering of a missing recording line (a ROM that words it differently) is for the dump only.
     */
    class Options(
        val own: Answer?, val recheck: Boolean, val startup: Boolean,
    )

    fun lookup(
        context: Context,
        service: IRecorderService,
        rememberedWhy: VoipLiveOwners.Why?,
        appSeesVoiceRecording: Boolean,
        callWasActive: Boolean,
        noteUnproven: Boolean = true,
        trace: (SafeLine) -> Unit = {},
        dumpAllowed: Boolean = true,
        slot: String? = VoipOwnersReader.slotOf(service),
        options: Options? = null,
    ): Answer {
        val pm = context.packageManager
        val packagesFor = { uid: Int -> runCatching { pm.getPackagesForUid(uid) }.getOrNull().orEmpty().toList() }
        val modern = options != null && com.baba.callvault.server.RecorderApiLevel.of(service, trace) >= com.baba.callvault.server.VoipJudgeRead.SINCE_LEVEL
        val own = options?.own?.takeIf { modern }
        val read = own?.read?.copy(dump = null) ?: VoipOwnersReader.read(
            service, skipLive = rememberedWhy != null, rememberedWhy = rememberedWhy ?: VoipLiveOwners.Why.UNKNOWN_ANSWER, trace = trace,
            dumpAllowed = dumpAllowed, slot = slot, modern = modern,
        )
        val owners = read.owners
        var complete = owners?.partial != true
        val resolve = { uid: Int -> packagesFor(uid).also { if (it.isEmpty() && VoipTelGateTrust.isAppUid(uid)) complete = false } }
        val players = owners?.let { VoipNormalModePolicy.voicePlayerPackages(it, resolve) }.orEmpty()
        val explicit = owners?.let { VoipNormalModePolicy.voiceRecorderPackages(it, resolve) }.orEmpty()
        val inferred = options?.startup == true && own == null && read.source is VoipOwnersReader.Source.Dump &&
            appSeesVoiceRecording && complete && owners != null && owners.recorders.isEmpty() &&
            owners.players.size == 1 && players.size == 1 && VoipTelGateTrust.isAppUid(owners.players.single().uid)
        val recorders = if (inferred) players else explicit
        if (own != null && (!complete || players != own.players || recorders != own.recorders)) {
            return Answer(read.copy(owners = null, crossed = true), emptySet(), emptySet(), null)
        }
        val evidence = if (owners == null) null else VoipNormalModeEvidence.read(context, pm, players, recorders,
            true, service, callWasActive, noteUnproven && !inferred, modern, options?.recheck == true,
            requireLive = inferred, deferEffects = true)
        val end = evidence?.telecomEpoch?.let { CallCandidatesJudgeFields.parse(mapOf("aepoch" to it)).epoch }
        val reply = evidence?.telecomReply
        val lostContext = own != null && (end == null || reply == null || contradicts(reply, players, recorders, resolve))
        if (evidence?.crossed == true || lostContext || own != null && !complete || (end != null && read.epoch != null && end != read.epoch)) {
            return Answer(read.copy(owners = null, crossed = true, epoch = end), emptySet(), emptySet(), null)
        }
        if (evidence != null) {
            val proven = VoipNormalModePolicy.provenOwners(players intersect recorders, evidence.standing)
            val live = evidence.telecom as? VoipNormalModePolicy.TelecomReading.Live
            if (!evidence.marksRead || !complete && proven.isEmpty() ||
                inferred && (live == null || proven.none { it in live.packages })) {
                return Answer(read.copy(owners = null), emptySet(), emptySet(), null)
            }
        }
        return Answer(read, players, recorders, evidence, own != null, complete = complete && !inferred)
    }

    private fun contradicts(
        reply: CallCandidatesAnswer.Parsed, players: Set<String>, recorders: Set<String>, resolve: (Int) -> List<String>,
    ): Boolean {
        val readable = setOf(CallCandidatesAnswer.State.READ, CallCandidatesAnswer.State.EMPTY)
        if (reply.playState in readable && reply.players.flatMap(resolve).toSet() != players) return true
        val captures = reply.caps.filter { it.source == CallCandidatesAnswer.VC }
        return reply.capState in readable && captures.flatMap { resolve(it.uid) }.toSet() != recorders
    }

    /** Admits the 1st, 2nd, 4th, 8th ... event, so a line that can repeat all night costs a handful of lines. Safe from any thread. */
    class TraceGate {
        private val seen = AtomicInteger(0)

        fun admit(): Boolean {
            val n = seen.incrementAndGet()
            return n and (n - 1) == 0
        }
    }

    /**
     * What one candidate remembers across its judges (main thread): whether its unproven pair was already counted in the quiet surface
     * (once per candidate, not once per judge), and which source changes and live-read faults were already written to the log.
     */
    class CandidateMemo {
        var pairNoted = false
            private set
        private var lastSource: VoipOwnersReader.Source? = null
        private var sourceGate = TraceGate()

        /** The live-read faults of this candidate (hung, busy, threw): the 1st, 2nd, 4th ... are written. */
        var liveFaultGate = TraceGate()
            private set

        /** Whether the next judge may count its unproven pair. */
        fun mayNotePair(): Boolean = !pairNoted

        fun pairWasNoted(evidence: VoipNormalModeEvidence?) { if (evidence?.notedPair == true) pairNoted = true }

        /** True when [source] differs from the last judge's and this is the 1st, 2nd, 4th, 8th ... change: only those are written. */
        fun admitSource(source: VoipOwnersReader.Source): Boolean {
            if (source == lastSource) return false
            lastSource = source
            return sourceGate.admit()
        }

        fun reset() {
            pairNoted = false
            lastSource = null
            sourceGate = TraceGate()
            liveFaultGate = TraceGate()
        }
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
