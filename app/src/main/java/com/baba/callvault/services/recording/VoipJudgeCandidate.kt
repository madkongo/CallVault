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

/** One uninterrupted pair. Only main touches this state. */
internal class VoipJudgeCandidate(val id: Long, val formed: Long, var sig: String) {
    enum class Fresh { NEW, JOINED, MARKS, HOST, EPOCH, RETRY }
    data class Tag(val candidateId: Long, val sig: String, val seq: Int, val slot: String,
        val fresh: Fresh?, val at: Long, val startup: Boolean, val recheck: Boolean)
    data class Pending(val tag: Tag, val answer: Answer)
    var startupAt = formed + Policy.HOLD_MS
    var settled = false
    val startup get() = !settled && fastTries < Policy.MAX_FAST_JUDGE_TRIES
    var blockedUntil = 0L
    var localFailures = 0
    var dirty = false
    var fresh: Fresh? = Fresh.NEW
    var freshAt = formed + Policy.HOLD_MS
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
    var unstartedSaid = false
    var hostMissingSaid = false
    var lineCounts = emptyMap<String, Int>()
    val ownersGate = Policy.JudgeLogGate()
    val judgeMemo = VoipJudgeLookup.CandidateMemo()
    var lookedUpObjects = emptySet<String>()
    var readSigs = emptySet<String>()
    var own = emptyMap<String, Answer>()
    var slot: String? = null

    fun objects(value: String): Set<String> =
        (value.substringAfter("p=").substringBefore(";").split(',') + value.substringAfter(";r=").split(','))
            .filter { it.isNotEmpty() }.toSet()

    fun started(tag: Tag, now: Long) {
        waiting = null
        localFailures = 0
        blockedUntil = 0
        dirty = false
        if (tag.startup) fastTries++
        if (tag.recheck) rechecks++
        started = true
        tries++
        if (tag.fresh == Fresh.HOST) {
            hostBackFloorMs = (hostBackFloorMs * 2).coerceIn(Policy.JUDGE_SLOW_RETRY_MS, Policy.JUDGE_SLOW_MAX_MS)
            hostBackAt = now + hostBackFloorMs
        }
        if (tag.fresh != null) fresh = null
        earlyAt = Long.MAX_VALUE
        val current = objects(sig)
        lookedUpObjects = ((lookedUpObjects - current) + current).toList().takeLast(64).toSet()
        readSigs = ((readSigs - sig) + sig).toList().takeLast(8).toSet()
    }

    fun recordDump(kind: LookupKind, now: Long) {
        pacer = Policy.growDumpGap(pacer, kind)
        dumpFloorAtMs = now + maxOf(DUMP_FLOOR_MIN, pacer.gaps.getValue(kind))
    }

    fun remember(tag: Tag, a: Answer) {
        if (a.contextOnly || a.players.intersect(a.recorders).isEmpty() || '?' in tag.sig ||
            tag.sig.substringAfter(";r=").split(',').any { it.startsWith("0/") } || a.read.epoch?.deaths == null) return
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
