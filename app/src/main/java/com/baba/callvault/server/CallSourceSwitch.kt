/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet
import java.util.concurrent.atomic.AtomicBoolean

/** Where the far side of the carrier recording comes from. */
internal enum class FarSrc { VC_FAR, SINK }

/** Where the user's side comes from: always the voice call's own near channel, except the gated K3 microphone. */
internal enum class NearSrc { VC, MIC }

/** The closed list of answers of `switchCallSource` (the app logs the code as it is; nothing but codes and small values crosses). */
internal enum class SwitchCode {
    READY, OK, HEARD, SILENT, UNAVAILABLE, BUSY,
    REFUSED_DISABLED, REFUSED_BAD_ARGS, REFUSED_NO_TOKEN, REFUSED_STALE_CALL, REFUSED_STALE_SEQ, REFUSED_STOPPED, REFUSED_TIMEOUT,
    REFUSED_NO_COMPOSITE, REFUSED_OTHER_CAPTURE, REFUSED_NOT_CLEARED,
    MIX_NOT_ARMED, MIX_TOO_LATE, MIX_UNAVAILABLE, APP_VC_PLAYER, ERROR,
}

/** What the loopback policy says about whether a far side could be captured from the sink at all (design §2.2 condition 5). */
internal enum class MixState { READY, NOT_ARMED, TOO_LATE, UNAVAILABLE }

/** The one line every call answers: `v1;code=OK;far=SINK;near=VC;seq=5[;d=<detail>]`. */
internal data class SwitchReply(val code: SwitchCode, val far: FarSrc, val near: NearSrc, val seq: Int, val detail: String? = null) {
    fun encode(): String = "v1;code=${code.name};far=${far.name};near=${near.name};seq=$seq" + (detail?.takeIf { it.isNotEmpty() }?.let { ";d=$it" } ?: "")

    companion object {
        fun parse(line: String?): SwitchReply? {
            if (line == null || !line.startsWith("v1;")) return null
            val kv = line.removePrefix("v1;").split(';').associate { p -> val i = p.indexOf('='); if (i < 0) return null else p.substring(0, i) to p.substring(i + 1) }
            return runCatching {
                SwitchReply(SwitchCode.valueOf(kv.getValue("code")), FarSrc.valueOf(kv.getValue("far")), NearSrc.valueOf(kv.getValue("near")), kv.getValue("seq").toInt(), kv["d"])
            }.getOrNull()
        }
    }
}

/** A probe's answer: HEARD / SILENT / UNAVAILABLE / APP_VC_PLAYER, and the sink's 20 ms-hop envelope (hex) for the near test. */
internal class ProbeAnswer(val code: SwitchCode, val envelopeHex: String)

/** What the switch needs from the recorder. Every call is local or bounded. */
internal interface SwitchDeps {
    fun nowMs(): Long

    /** The generation of the open call [callToken] belongs to; null when no open call has this token (a stale ask). It grows at every stop. */
    fun callGeneration(callToken: Long): Long?

    /** A recording of another kind, or an app-call (VoIP) session, runs (design §2.2 condition 4, re-checked here). */
    fun otherCaptureRunning(): Boolean
    fun mixState(): MixState

    /** This build is cleared for the K3 microphone (design §4.5). Never true in a shipped build before the owner's check. */
    fun micNearCleared(): Boolean
}

/** The composite source's selector, as the switch uses it (the real one is the recorder's CallComposite; slice (b) onward). */
internal interface CompositePort {
    fun far(): FarSrc
    fun near(): NearSrc

    /** Opens the sink as an UNSELECTED candidate. Stale [gen] after the open: the composite disposes it itself. */
    fun openCandidate(uids: CarrierUidSet?, gen: Long): SwitchCode

    /** Deselects the sink and closes it; idempotent; never throws. */
    fun closeCandidate()
    fun select(far: FarSrc, gen: Long): SwitchCode
    fun selectMic(gen: Long): SwitchCode

    /** The app's learned channel map (the user's VOICE_CALL channel), told with a switch call. Default: ignored by a port that has no composite. */
    fun setNearChannel(ch: Int) {}
}

internal interface ProbePort {
    /** Opens the sink, reads up to 6 s of ACTIVE time, releases it in finally. Stops at once when [stop] is true. */
    fun probe(uids: CarrierUidSet?, stop: () -> Boolean): ProbeAnswer
}

/**
 * The recorder side of #393 (design W5-G02-D3 r1.1 §1-§5): `switchCallSource`. It keeps these rules.
 *  1. A build with the feature off answers REFUSED_DISABLED to everything and touches nothing (the enable gate).
 *  2. Every call is checked in this order: arguments, token, call generation, seq. A seq repeated or older is REFUSED_STALE_SEQ, so a binder retry never repeats an action.
 *  3. The far switch (K2) opens no voice input and no microphone, and is bounded by [K2_DEADLINE_MS]; a late or stale one closes the sink at once.
 *  4. `MIC_NEAR` is refused unless the build is cleared; the composite's microphone is unreachable otherwise.
 *  5. A close never needs a composite: it is always OK, so a declared failure can always deselect the sink.
 */
internal class CallSourceSwitch(
    private val deps: SwitchDeps,
    private val enabled: () -> Boolean,
    private val composite: CompositePort?,
    private val probePort: ProbePort?,
) {
    private val probeBusy = AtomicBoolean(false)
    private val probeCancel = AtomicBoolean(false)
    private val seqLock = Any()
    private var lastToken = 0L
    private var lastSeq = Int.MIN_VALUE

    fun switchCallSource(target: String?, callToken: Long, seq: Int, flags: Int): SwitchReply {
        fun reply(code: SwitchCode, detail: String? = null) = SwitchReply(code, composite?.far() ?: FarSrc.VC_FAR, composite?.near() ?: NearSrc.VC, seq, detail)
        if (!enabled()) return reply(SwitchCode.REFUSED_DISABLED)
        val op = Op.of(flags) ?: return reply(SwitchCode.REFUSED_BAD_ARGS)
        val head = target?.substringBefore(';')
        val wanted = Target.of(head)
        val needsTarget = op != Op.PROBE_CANCEL && op != Op.CANDIDATE_CLOSE
        if (needsTarget && wanted == null) return reply(SwitchCode.REFUSED_BAD_ARGS)
        // Rule 5 (r5 Kotlin M2): a close and a cancel are ALWAYS accepted, before the token and the call generation are looked at. A declared failure at a call boundary (a token already 0, a
        // generation that has moved on) must still deselect the sink; both only ever take something away.
        if (op == Op.CANDIDATE_CLOSE) { runCatching { composite?.closeCandidate() }; return reply(SwitchCode.OK) }
        if (op == Op.PROBE_CANCEL) { probeCancel.set(true); return reply(SwitchCode.OK) }
        if (callToken == 0L) return reply(SwitchCode.REFUSED_NO_TOKEN)
        val gen = deps.callGeneration(callToken) ?: return reply(SwitchCode.REFUSED_STALE_CALL)
        // A close and a cancel are never refused for their seq: a declared failure must always be able to deselect the sink.
        if (op != Op.CANDIDATE_CLOSE && op != Op.PROBE_CANCEL && !acceptSeq(callToken, seq)) return reply(SwitchCode.REFUSED_STALE_SEQ)
        val tail = target?.substringAfter(';', "")
        // The user's channel, when the app tells it, goes to the composite before anything below runs (a sink is never selected on a guess).
        CompositeSource.nearOf(tail)?.let { runCatching { composite?.setNearChannel(it) } }
        val uids = CarrierUidSet.decode(CompositeSource.withoutNear(tail))
        return when (op) {
            Op.CHECK -> reply(check())
            Op.PROBE -> probe(uids, ::reply)
            Op.PROBE_CANCEL -> { probeCancel.set(true); reply(SwitchCode.OK) }
            Op.CANDIDATE_OPEN -> openCandidate(uids, callToken, gen, ::reply)
            Op.CANDIDATE_CLOSE -> { runCatching { composite?.closeCandidate() }; reply(SwitchCode.OK) }
            Op.SWITCH -> change(wanted!!, callToken, gen, ::reply)
        }
    }

    private fun acceptSeq(token: Long, seq: Int): Boolean = synchronized(seqLock) {
        if (token != lastToken) { lastToken = token; lastSeq = Int.MIN_VALUE }
        if (seq <= lastSeq) false else { lastSeq = seq; true }
    }

    /** READY only when nothing else captures and the policy can give a sink (design §2.2 condition 4-5). */
    private fun check(): SwitchCode = when {
        deps.otherCaptureRunning() -> SwitchCode.REFUSED_OTHER_CAPTURE
        else -> when (deps.mixState()) {
            MixState.READY -> SwitchCode.READY
            MixState.NOT_ARMED -> SwitchCode.MIX_NOT_ARMED
            MixState.TOO_LATE -> SwitchCode.MIX_TOO_LATE
            MixState.UNAVAILABLE -> SwitchCode.MIX_UNAVAILABLE
        }
    }

    private fun probe(uids: CarrierUidSet?, reply: (SwitchCode, String?) -> SwitchReply): SwitchReply {
        val port = probePort ?: return reply(SwitchCode.UNAVAILABLE, null)
        val gate = check()
        if (gate != SwitchCode.READY) return reply(gate, null)
        if (!probeBusy.compareAndSet(false, true)) return reply(SwitchCode.BUSY, null)
        probeCancel.set(false)
        try {
            val answer = port.probe(uids) { probeCancel.get() }
            return reply(answer.code, answer.envelopeHex)
        } finally {
            probeBusy.set(false)
        }
    }

    private fun openCandidate(uids: CarrierUidSet?, token: Long, gen: Long, reply: (SwitchCode, String?) -> SwitchReply): SwitchReply {
        val c = composite ?: return reply(SwitchCode.REFUSED_NO_COMPOSITE, null)
        val gate = check()
        if (gate != SwitchCode.READY) return reply(gate, null)
        val code = c.openCandidate(uids, gen)
        if (deps.callGeneration(token) != gen) { c.closeCandidate(); return reply(SwitchCode.REFUSED_STOPPED, null) }
        return reply(code, null)
    }

    private fun change(wanted: Target, token: Long, gen: Long, reply: (SwitchCode, String?) -> SwitchReply): SwitchReply {
        val c = composite ?: return reply(SwitchCode.REFUSED_NO_COMPOSITE, null)
        when (wanted) {
            Target.SINK -> check().let { if (it != SwitchCode.READY) return reply(it, null) }
            Target.MIC_NEAR -> if (!deps.micNearCleared()) return reply(SwitchCode.REFUSED_NOT_CLEARED, null)
            Target.VC_FAR -> {}
        }
        val started = deps.nowMs()
        val code = when (wanted) {
            Target.SINK -> c.select(FarSrc.SINK, gen)
            Target.VC_FAR -> c.select(FarSrc.VC_FAR, gen)
            Target.MIC_NEAR -> c.selectMic(gen)
        }
        val stale = deps.callGeneration(token) != gen
        val late = deps.nowMs() - started > K2_DEADLINE_MS
        if ((stale || late) && wanted == Target.SINK) {
            c.closeCandidate()
            return reply(if (stale) SwitchCode.REFUSED_STOPPED else SwitchCode.REFUSED_TIMEOUT, null)
        }
        if (stale) return reply(SwitchCode.REFUSED_STOPPED, null)
        return reply(code, null)
    }

    private enum class Op {
        SWITCH, CHECK, PROBE, PROBE_CANCEL, CANDIDATE_OPEN, CANDIDATE_CLOSE;

        companion object {
            fun of(flags: Int): Op? = when (flags) {
                0 -> SWITCH; FLAG_CHECK -> CHECK; FLAG_PROBE -> PROBE; FLAG_PROBE_CANCEL -> PROBE_CANCEL
                FLAG_CANDIDATE_OPEN -> CANDIDATE_OPEN; FLAG_CANDIDATE_CLOSE -> CANDIDATE_CLOSE
                else -> null
            }
        }
    }

    private enum class Target {
        SINK, VC_FAR, MIC_NEAR;

        companion object { fun of(s: String?): Target? = values().firstOrNull { it.name == s } }
    }

    companion object {
        const val FLAG_CHECK = 1
        const val FLAG_PROBE = 2
        const val FLAG_PROBE_CANCEL = 4
        const val FLAG_CANDIDATE_OPEN = 8
        const val FLAG_CANDIDATE_CLOSE = 16

        /** Design §2.6: a K2 in the recorder (the sink open is bounded 1 s inside it). */
        const val K2_DEADLINE_MS = 1_500L
    }
}
