/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipJudgeLookup.Answer
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.Verdict
import com.baba.callvault.services.recording.VoipNormalModePolicy as Policy

/** One candidate, including its C1 continuations. Only main touches this state. */
internal class VoipJudgeCandidate(val id: Long, val formed: Long, var sig: String) {
    enum class Fresh { NEW, JOINED, MARKS, HOST, EPOCH, RETRY }
    data class Tag(val candidateId: Long, val sig: String, val seq: Int, val slot: String,
        val fresh: Fresh?, val probe: Boolean, val verify: Boolean, val tap: Boolean)
    data class Pending(val tag: Tag, val answer: Answer)
    data class Parked(val candidate: VoipJudgeCandidate, val ended: Long, val due: Long?, var pending: Pending? = null)

    var fresh: Fresh? = Fresh.NEW
    var freshAt = formed + Policy.HOLD_MS
    var probe = true
    var final = false
    var answered = false
    var started = false
    var tries = 0
    var fastTries = 0
    var pacer = Policy.SlowPacer()
    var gapResets = 0
    var dumpFloorAtMs = 0L
    var slowAt = Long.MAX_VALUE
    var earlyAt = Long.MAX_VALUE
    var waiting: String? = null
    var hostBackFloorMs = 0L
    var hostBackAt = 0L
    var last: Verdict? = null
    var reason = VoipJudgeLookup.whyLine(null, null)
    var recheckAt = Long.MAX_VALUE
    var rechecks = 0
    var verifiedOnce = false
    var forceTap = false
    var contradicted = false
    var unstartedSaid = false
    var hostMissingSaid = false
    var lineCounts = emptyMap<String, Int>()
    val ownersGate = Policy.JudgeLogGate()
    val judgeMemo = VoipJudgeLookup.CandidateMemo()
    var lookedUpObjects = emptySet<String>()
    var readSigs = emptySet<String>()
    var own = emptyMap<String, Answer>()
    var slot: String? = null

    val verifyAt: Long get() = if (!verifiedOnce && last == Verdict.NO_CALL_BY_RECORDER_CHECK &&
        VoipRecorderCheck.Source.VOICE_COMMUNICATION in VoipRecorderCheck.sourcesOf(sig).orEmpty()) formed + 60_000 else Long.MAX_VALUE

    fun objects(value: String): Set<String> =
        (value.substringAfter("p=").substringBefore(";").split(',') + value.substringAfter(";r=").split(','))
            .filter { it.isNotEmpty() }.toSet()

    fun started(tag: Tag, now: Long) {
        waiting = null
        probe = false
        if (tag.probe) return
        started = true
        tries++
        if (tag.fresh == Fresh.HOST) {
            hostBackFloorMs = (hostBackFloorMs * 2).coerceIn(Policy.JUDGE_SLOW_RETRY_MS, Policy.JUDGE_SLOW_MAX_MS)
            hostBackAt = now + hostBackFloorMs
        }
        if (tag.verify) verifiedOnce = true
        forceTap = false
        fresh = null
        earlyAt = Long.MAX_VALUE
        slowAt = Long.MAX_VALUE
        val current = objects(sig)
        lookedUpObjects = ((lookedUpObjects - current) + current).toList().takeLast(64).toSet()
        readSigs = ((readSigs - sig) + sig).toList().takeLast(8).toSet()
    }

    fun recordDump(kind: LookupKind, now: Long) {
        pacer = Policy.growDumpGap(pacer, kind)
        dumpFloorAtMs = now + maxOf(DUMP_FLOOR_MIN, pacer.gaps.getValue(kind))
    }

    fun remember(tag: Tag, a: Answer) {
        if (a.contextOnly || a.players.isEmpty() || a.recorders.isEmpty() || a.read.epoch?.deaths == null) return
        own = ((own - tag.sig) + (tag.sig to a)).toList().takeLast(8).toMap()
    }

    fun resetEpoch() {
        own = emptyMap()
        lookedUpObjects = emptySet()
        readSigs = emptySet()
        final = false
    }

    companion object {
        const val DUMP_FLOOR_MIN = 10_000L
        const val UNSTARTED_MS = 20_000L
    }
}
