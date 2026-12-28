/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.Handler
import android.os.SystemClock
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.VoipJudgeCandidate.Fresh
import com.baba.callvault.services.recording.VoipJudgeCandidate.Pending
import com.baba.callvault.services.recording.VoipJudgeCandidate.Tag
import com.baba.callvault.services.recording.VoipJudgeHistory as History
import com.baba.callvault.services.recording.VoipJudgeLookup.Answer
import com.baba.callvault.services.recording.VoipNormalModePolicy as Policy
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.Verdict
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines as Lines
import com.baba.callvault.utils.safelog.templates.VoipLines

/** Main-thread scheduler. Startup has its own deadline. Ordinary duties share the earliest eligible wake. */
internal class VoipJudgeDriver(
    private val clock: VoipJudgeClock, private val handler: Handler, private val record: (SafeLine) -> Unit,
) {
    private var state: History.State
        get() = History.state
        set(value) { History.state = value }
    private var serial = 0L
    private var current: VoipJudgeCandidate? = null
    val candidate get() = checkNotNull(current)
    val busySlots = mutableSetOf<String>()
    val currentReadRunning get() = current?.slot in busySlots
    private val now get() = SystemClock.elapsedRealtime()

    init {
        if (state.hourStart == null) state = state.copy(hourStart = now, bucket = VoipJudgeSignal.Bucket(atMs = now))
    }

    private fun hour() {
        if (now - (state.hourStart ?: now) < History.HOUR_MS) return
        if (state.hour != History.Hour()) record(state.hour.line())
        state = state.copy(hourStart = now, hour = History.Hour())
    }

    fun sayDaily(line: SafeLine) {
        val (next, ok, count) = History.admitDaily(state, now)
        state = next
        if (ok) record(VoipOwnersReader.withUnsaid(line, count))
    }

    private fun say(key: String, line: SafeLine) {
        val c = current ?: return
        val n = (c.lineCounts[key] ?: 0) + 1
        c.lineCounts = c.lineCounts + (key to n)
        if (n and (n - 1) == 0) sayDaily(line) else state = History.notSaid(state)
    }

    fun carry(line: SafeLine): SafeLine {
        val count = state.unsaid + state.collapsed
        state = state.copy(unsaid = 0, collapsed = 0)
        return VoipOwnersReader.withUnsaid(line, count)
    }

    private val unstarted = Runnable {
        val c = current ?: return@Runnable
        c.unstartedSaid = true
        val key = c.reason.render()
        if (state.lastDecision == key) state = state.copy(collapsed = state.collapsed + 1)
        else {
            record(carry(SafeLine.of(Lines.DET_JUDGE_UNSTARTED, Arg.line(c.reason))))
            state = state.copy(lastDecision = key)
        }
    }

    fun observe(sig: VoipJudgeSignal.Sig) {
        hour()
        if (state.sig.value == sig.value) return
        state = History.observe(state, sig)
        val ids = sig.value.substringBefore(";").removePrefix("p=").split(',').mapNotNull { it.toIntOrNull() }.toSet()
        if (ids.any { it !in state.piids && it < state.highest }) say("low", SafeLine.of(Lines.DET_SIG_PIID_LOW))
        state = state.copy(piids = ((state.piids - ids) + ids).toList().takeLast(512).toSet(),
            highest = maxOf(state.highest, ids.maxOrNull() ?: -1))
        if (sig.unparsed > 0) say("unparsed", VoipOwnersReader.unparsedLine(sig.unparsed))
        val (next, words) = History.newUnknownWords(state, sig.unknownWords)
        state = next
        for (word in words) say("unknown", VoipOwnersReader.unknownStateLine(word.length))
        val c = current ?: return
        if (!sig.pullWorthy || c.sig == sig.value) return
        val added = c.objects(sig.value) - c.objects(c.sig)
        c.sig = sig.value
        c.own = emptyMap()
        c.dirty = true
        if (added.any { it !in c.lookedUpObjects }) fresh(Fresh.JOINED, now + Policy.HOLD_MS)
        else if (c.started && c.fresh == null && sig.value !in c.readSigs && busySlots.isEmpty()) {
            c.final = false
            early(now)
        }
    }

    fun candidateFormed() {
        clock.reset()
        val c = VoipJudgeCandidate(++serial, now, state.sig.value)
        state.paused?.let { p ->
            c.started = p.spent > 0
            c.fastTries = p.spent
            c.startupAt = maxOf(c.startupAt, p.next)
            c.slowAt = p.slow
            c.dumpFloorAtMs = p.floor
            c.pacer = p.pacer
            c.blockedUntil = c.startupAt
            if (c.started) c.fresh = null
            state = state.copy(paused = null)
        }
        current = c
        handler.postDelayed(unstarted, VoipJudgeCandidate.UNSTARTED_MS)
        schedule()
    }

    fun candidateEnded(stopping: Boolean = false) {
        val c = current
        if (!stopping && state.paused != null) state = state.copy(paused = null)
        else if (stopping && c != null) {
            val slow = if (c.slowAt == Long.MAX_VALUE && !c.startup) now + Policy.JUDGE_SLOW_RETRY_MS else c.slowAt
            state = state.copy(paused = History.Progress(c.fastTries, maxOf(c.startupAt, c.blockedUntil),
                slow, c.dumpFloorAtMs, c.pacer))
        }
        current = null
        handler.removeCallbacks(unstarted)
        clock.reset()
    }

    private fun fresh(event: Fresh, at: Long) {
        val c = current ?: return
        if (c.final) say("reopen", VoipOwnersReader.reopenFinalLine())
        c.final = false
        c.own = emptyMap()
        c.dirty = true
        if (!c.started) { schedule(); return }
        c.freshAt = if (c.fresh == null || c.fresh == Fresh.RETRY || c.fresh == Fresh.HOST) at else minOf(at, c.freshAt)
        c.fresh = event
        schedule()
    }

    fun marksChanged() {
        state = state.copy(memo = emptyMap(), sigSeq = state.sigSeq + 1)
        fresh(Fresh.MARKS, now)
    }

    fun hostBackNow() {
        val c = current ?: return
        if (c.localFailures > 0 && c.hostMissingSaid && RecorderConnection.service != null) {
            say("host", VoipOwnersReader.pulledLine(Policy.PullReason.HOST_BACK, now - c.formed))
            c.hostMissingSaid = false
            c.blockedUntil = 0
            schedule()
            return
        }
        val replacement = RecorderConnection.service?.let { VoipOwnersReader.slotOf(it) }
        if (replacement != null && replacement != c.slot && currentReadRunning) {
            c.slot = null
            c.waiting = null
            c.own = emptyMap()
            c.dirty = true
            c.startupAt = now
            if (c.startup) schedule() else fresh(Fresh.HOST, maxOf(now, c.hostBackAt))
            return
        }
        if (c.waiting != null && replacement != null && replacement !in busySlots && busySlots.size < MAX_LOOKUP_THREADS) {
            c.waiting = null
            schedule()
        }
        // A parsed reply can still lack one side. Only a distinct binder earns a new HOST event.
        if (replacement == null || replacement == c.slot || c.final || c.fresh == Fresh.HOST || c.startup) return
        if (c.answered && c.last != Verdict.NO_VOICE_PLAYER && c.last != Verdict.NO_VOICE_RECORDING) return
        if (c.slot in busySlots) return
        if (c.fresh != null && c.fresh != Fresh.RETRY) return
        fresh(Fresh.HOST, maxOf(now, c.hostBackAt))
    }

    private fun early(at: Long) {
        val c = candidate
        c.earlyAt = minOf(c.earlyAt, at)
        if (state.bucket.nextTokenAt(now) > at) say("token", VoipOwnersReader.budgetSpentLine(state.bucket.nextTokenAt(now) - now))
        schedule()
    }

    private fun eventAt(c: VoipJudgeCandidate): Long {
        if (c.fresh == null) return Long.MAX_VALUE
        if (!c.started) return c.startupAt
        return maxOf(c.freshAt, state.lastFStartAtMs?.plus(History.MIN_F_GAP_MS) ?: 0L)
    }

    private fun due(c: VoipJudgeCandidate): Long {
        val early = maxOf(c.earlyAt, state.bucket.nextTokenAt(now))
        val at = if (c.startup) c.startupAt else minOf(eventAt(c), c.recheckAt, c.slowAt, early)
        return maxOf(at, c.blockedUntil, History.eligibleAt(state, !c.started))
    }

    private fun schedule() {
        val c = current ?: return
        if (c.final || c.waiting != null || currentReadRunning) return
        val at = due(c)
        if (at != Long.MAX_VALUE) clock.schedule(maxOf(0L, at - now))
    }

    data class Plan(val tag: Tag, val options: VoipJudgeLookup.Options, val allowed: Boolean)

    // Main cannot consume the posted reply until launch returns. Charge only a created worker.
    fun start(service: IRecorderService, launch: (Plan) -> Unit): Plan? {
        hour()
        val c = candidate
        val key = VoipOwnersReader.slotOf(service) ?: run { localFailure(); return null }
        if (c.final || due(c) > now) { schedule(); return null }
        if (key in busySlots || busySlots.size >= MAX_LOOKUP_THREADS || currentReadRunning) {
            c.waiting = key
            say("busy", SafeLine.of(VoipLines.DET_JUDGE_BUSY, Arg.count(c.tries)))
            return null
        }
        val at = now
        val event = c.fresh?.takeIf { !c.started || c.freshAt <= at && (c.startup || eventAt(c) <= at) }
        val recheck = c.recheckAt <= at
        val early = !c.startup && event == null && !recheck && at < c.slowAt
        val own = c.own[c.sig]?.takeIf { event == null && !c.dirty && c.slot == key }
        val tag = Tag(c.id, c.sig, state.sigSeq, key, event, at, c.startup, recheck)
        val plan = Plan(tag, VoipJudgeLookup.Options(own, recheck, c.startup), c.startup || event != null || at >= c.dumpFloorAtMs)
        try {
            launch(plan)
        } catch (failure: Throwable) {
            if (failure is Error && failure !is OutOfMemoryError) throw failure
            localFailure()
            say("launch", SafeLine.of(Lines.DET_JUDGE_LAUNCH_FAILED, Arg.cls(failure)))
            return null
        }
        val times = state.dispatches.dropWhile { at - it >= History.HOUR_MS } + at
        state = state.copy(dispatches = times, bucket = if (early) checkNotNull(state.bucket.take(at)) else state.bucket)
        if (times.size > History.HOURLY_LIMIT) record(SafeLine.of(Lines.DET_JUDGE_OVERRUN, Arg.count(times.size)))
        if (event != null) stamp(event)
        c.started(tag, at)
        c.slot = key
        busySlots += key
        return plan
    }

    fun invalidateSnapshot() {
        current?.own = emptyMap()
        state = state.copy(sigSeq = state.sigSeq + 1)
    }

    fun localFailure() {
        val c = current ?: return
        c.localFailures++
        val delay = if (c.localFailures < Policy.MAX_FAST_JUDGE_TRIES) Policy.JUDGE_RETRY_MS else {
            val paced = Policy.afterSlowJudge(c.pacer, LookupKind.NONE, null)
            c.pacer = paced.pacer
            paced.delayMs
        }
        c.blockedUntil = now + delay
        schedule()
    }

    private fun stamp(event: Fresh) {
        val h = state.hour
        val next = when (event) {
            Fresh.NEW -> h.copy(new = h.new + 1)
            Fresh.JOINED -> h.copy(joined = h.joined + 1)
            Fresh.MARKS -> h.copy(marks = h.marks + 1)
            Fresh.HOST -> h.copy(host = h.host + 1)
            Fresh.EPOCH -> h.copy(epoch = h.epoch + 1)
            Fresh.RETRY -> h
        }
        state = state.copy(lastFStartAtMs = now, hour = next)
        if (event == Fresh.HOST) say("host", VoipOwnersReader.pulledLine(Policy.PullReason.HOST_BACK, now - candidate.formed))
        say(event.name, SafeLine.of(Lines.DET_JUDGE_F_EVENT, Arg.code(event)))
    }

    fun missing(line: SafeLine) {
        val c = candidate
        if (!c.hostMissingSaid) { c.hostMissingSaid = true; sayDaily(line) }
        c.answered = false
        c.reason = VoipJudgeLookup.whyLine(Policy.JudgeFailure.HOST_NOT_CONNECTED, null)
        localFailure()
    }

    fun complete(tag: Tag, a: Answer, service: IRecorderService): Pending? {
        busySlots -= tag.slot
        val live = current
        if (live != null && live.waiting != null && live.waiting !in busySlots) {
            live.waiting = null
            schedule()
        }
        count(tag, a)
        val c = live?.takeIf { it.id == tag.candidateId }
        if (c == null || c.slot != tag.slot) {
            sayDaily(VoipOwnersReader.staleDropLine(live?.tries ?: 0))
            return null
        }
        val gone = a.read.dead || RecorderConnection.service !== service ||
            !runCatching { service.asBinder().isBinderAlive }.getOrDefault(false)
        c.startupAt = now + Policy.JUDGE_RETRY_MS
        if (tag.recheck && !a.dumpDeferred) c.recheckAt = if (c.rechecks < 2) now + Policy.JUDGE_SLOW_RETRY_MS else Long.MAX_VALUE
        if (a.read.ranDump() && (tag.at >= c.dumpFloorAtMs || !tag.startup && tag.fresh != null)) {
            c.recordDump(a.note.kind, now)
        }
        return Pending(tag, if (gone) a.copyDead() else a)
    }

    private fun count(tag: Tag, a: Answer) {
        val h = state.hour
        state = state.copy(hour = h.copy(
            owners = h.owners + if (a.contextOnly) 0 else 1,
            dumps = h.dumps + if (a.read.ranDump()) 1 else 0,
            telecom = h.telecom + if (a.evidence?.telecomDump == true) 1 else 0,
        ))
    }

    private fun VoipOwnersReader.Result.ranDump() = dump == VoipOwnersReader.DumpOutcome.ANSWERED ||
        dump == VoipOwnersReader.DumpOutcome.THREW || dump == VoipOwnersReader.DumpOutcome.TIMED_OUT || dump == VoipOwnersReader.DumpOutcome.NO_ANSWER

    private fun Answer.copyDead() = Answer(read.copy(dead = true, owners = null), emptySet(), emptySet(), null)

    private fun acceptEpoch(a: Answer): Boolean {
        val end = a.read.epoch
        val old = state.epoch
        if (old != null && end != null && old.nonce == end.nonce && (end.deaths ?: Long.MAX_VALUE) < (old.deaths ?: -1)) return false
        if (old == null && end != null) state = state.copy(epoch = end)
        if (old != null && old != end) {
            state = state.copy(epoch = end, memo = emptyMap())
            candidate.resetEpoch()
            if (end != null && old.nonce == end.nonce && (end.deaths ?: 0) > (old.deaths ?: 0) &&
                now - (state.lastEpochLine ?: -History.MEMO_TTL_MS) >= History.MEMO_TTL_MS) {
                record(SafeLine.of(Lines.DET_JUDGE_EPOCH))
                state = state.copy(lastEpochLine = now)
            }
        }
        return !a.read.crossed
    }

    fun reject(tag: Tag, a: Answer) {
        val c = candidate
        c.own = emptyMap()
        say("unstable", VoipOwnersReader.unstableLine(c.tries))
        verdict(tag, a, null, true)
    }

    fun accept(tag: Tag, a: Answer): Boolean {
        val c = candidate
        if (a.read.dead || state.sigSeq != tag.seq || !acceptEpoch(a)) {
            reject(tag, a)
            return false
        }
        if (a.owners != null) { c.hostBackFloorMs = 0; c.hostBackAt = 0 }
        if (a.dumpDeferred) {
            if (tag.recheck) c.rechecks--
            if (c.slowAt <= tag.at) c.slowAt = maxOf(now, c.dumpFloorAtMs)
            // Without reusable owners a due Telecom recheck needs this same dump.
            // Leaving its deadline in the past would immediately repost the lookup.
            if (tag.recheck) c.recheckAt = maxOf(now, c.dumpFloorAtMs)
            say("floor", VoipOwnersReader.dumpFloorLine(maxOf(0L, c.dumpFloorAtMs - now)))
            schedule()
            return false
        }
        if (a.read.dump == VoipOwnersReader.DumpOutcome.TIMED_OUT || a.read.dump == VoipOwnersReader.DumpOutcome.BUSY)
            say("hung", VoipOwnersReader.hostHungLine())
        if (a.evidence?.telecomGateUnread == true) say("gate", VoipOwnersReader.telGateUnreadLine(c.tries))
        return true
    }

    fun sayOwners(line: SafeLine) { candidate.ownersGate.admit(line)?.let(::sayDaily) }

    fun verdict(tag: Tag, a: Answer, verdict: Verdict?, pair: Boolean): Policy.JudgeNext {
        val c = candidate
        val stable = state.sigSeq == tag.seq && '?' !in tag.sig
        if (!stable) say("unstable", VoipOwnersReader.unstableLine(c.tries))
        val settled = stable && a.complete && a.evidence?.marksRead == true && a.owners != null && !a.contextOnly
        if (stable && verdict == Verdict.NO_TELECOM_CALL && a.complete && a.owners != null) c.remember(tag, a)
        c.last = verdict
        c.answered = verdict != null && a.complete
        val failure = if (verdict == null) Policy.JudgeFailure.NO_ANSWER else null
        c.reason = VoipJudgeLookup.whyLine(failure, verdict)
        val next = Policy.afterJudge(failure, verdict, pair, c.fastTries, retryAvailable = !tag.startup && !a.read.dead && tag.fresh != null && tag.fresh != Fresh.RETRY, settled = settled)
        if (next == Policy.JudgeNext.STARTED) return next
        if (c.fresh != null && next == Policy.JudgeNext.FINAL) { schedule(); return Policy.JudgeNext.RETRY_AFTER_LOOKUP }
        if (next == Policy.JudgeNext.FINAL) {
            c.settled = true
            c.final = true
            val epoch = a.read.epoch
            if (epoch?.deaths != null) state = History.put(state, tag.sig, History.MemoEntry(a.players.intersect(a.recorders), epoch, now))
            return next
        }
        c.recheckAt = when {
            verdict != Verdict.NO_TELECOM_CALL || c.rechecks >= 2 || a.evidence?.telecomDump == true && !a.evidence.rechecked -> Long.MAX_VALUE
            c.rechecks == 0 -> c.formed + VoipJudgeCandidate.UNSTARTED_MS
            a.evidence?.rechecked == true -> now + Policy.JUDGE_SLOW_RETRY_MS
            else -> c.recheckAt
        }
        if (failure != null) {
            val delay = if (c.startup) Policy.JUDGE_RETRY_MS else if (next == Policy.JudgeNext.RETRY_LATER) maxOf(Policy.JUDGE_RETRY_MS,
                (state.lastFStartAtMs ?: now) + History.MIN_F_GAP_MS - now) else maxOf(Policy.JUDGE_SLOW_RETRY_MS, c.dumpFloorAtMs - now)
            say("failure", SafeLine.of(VoipLines.DET_JUDGE_NO_ANSWER, Arg.count(c.tries), Arg.line(c.reason), Arg.ms(delay)))
        }
        val kind = kind(c, a, pair)
        val startupContext = kind == LookupKind.CONTEXT && tag.startup && c.slowAt > now
        if (startupContext || c.slowAt == Long.MAX_VALUE || tag.at >= c.slowAt) {
            slowJudged(kind, a.note.answerKey(failure, verdict))
        } else schedule()
        if (!tag.startup && next == Policy.JudgeNext.RETRY_LATER && c.fresh == null) {
            fresh(Fresh.RETRY, now + Policy.JUDGE_RETRY_MS)
        }
        return next
    }

    private fun kind(c: VoipJudgeCandidate, a: Answer, pair: Boolean): LookupKind = when {
        c.last == null -> a.note.kind
        c.sig in c.own || !pair || c.last == Verdict.CARRIER_CALL || c.last == Verdict.MODE_IS_NOT_NORMAL ||
            c.last == Verdict.CALL_ALREADY_ACTIVE -> LookupKind.CONTEXT
        else -> a.note.kind
    }

    private fun slowJudged(kind: LookupKind, key: String?) {
        val c = candidate
        val paced = Policy.afterSlowJudge(c.pacer, kind, key, c.gapResets)
        val dump = kind != LookupKind.CONTEXT && kind != LookupKind.LIVE && c.dumpFloorAtMs > now
        if (!dump) c.pacer = paced.pacer
        if (!dump && paced.usedReset) c.gapResets++
        val delay = if (dump) maxOf(Policy.JUDGE_SLOW_RETRY_MS, c.dumpFloorAtMs - now) else paced.delayMs
        c.slowAt = now + delay
        if (Policy.logSlowCheck(c.tries)) sayDaily(VoipOwnersReader.slowLine(c.tries, c.reason, kind, delay))
        schedule()
    }

    companion object {
        const val MAX_LOOKUP_THREADS = 8
    }
}
