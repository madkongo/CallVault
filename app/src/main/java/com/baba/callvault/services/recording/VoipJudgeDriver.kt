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
import com.baba.callvault.services.recording.VoipJudgeCandidate.Parked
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

/** Main-thread scheduler. A fresh event outranks every pending repeat, even during a read. */
internal class VoipJudgeDriver(
    private val clock: VoipJudgeClock, private val handler: Handler, private val record: (SafeLine) -> Unit,
) {
    private var state: History.State
        get() = History.state
        set(value) { History.state = value }
    private var serial = 0L
    private var parked: Parked? = null
    private var current: VoipJudgeCandidate? = null
    val candidate get() = checkNotNull(current)
    val busySlots = mutableSetOf<String>()
    val currentReadRunning get() = current?.slot in busySlots
    private val checks = mutableMapOf<String, VoipRecorderCheck>()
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
        if (added.any { it !in c.lookedUpObjects }) fresh(Fresh.JOINED, now + Policy.HOLD_MS)
        else if (c.started && c.fresh == null && sig.value !in c.readSigs && busySlots.isEmpty()) {
            c.final = false
            early(now)
        }
    }

    fun candidateFormed(): Pending? {
        clock.reset()
        val sig = state.sig
        val p = parked?.takeIf { sig.unparsed == 0 && it.candidate.sig == sig.value && now - it.ended <= FLAP_COALESCE_MS }
        parked = null
        val c = p?.candidate ?: VoipJudgeCandidate(++serial, now, sig.value)
        current = c
        if (!c.unstartedSaid) handler.postDelayed(unstarted, maxOf(0L, c.formed + VoipJudgeCandidate.UNSTARTED_MS - now))
        p?.pending?.let { pending ->
            val service = RecorderConnection.service
            val sameHost = service != null && VoipOwnersReader.slotOf(service) == pending.tag.slot && service.asBinder().isBinderAlive
            val telecom = pending.answer.evidence?.telecom
            // A lobby can keep the same audio objects after its Telecom call ends.
            if (sameHost && telecom !is Policy.TelecomReading.Live && telecom != Policy.TelecomReading.Unread) return pending
            sayDaily(VoipOwnersReader.staleDropLine(c.tries))
            fresh(Fresh.RETRY, now + Policy.HOLD_MS)
            return null
        }
        when {
            p == null -> clock.schedule(Policy.HOLD_MS)
            c.final -> {
                c.probe = true
                c.final = false
                c.fresh = Fresh.NEW
                c.freshAt = now + Policy.HOLD_MS
                clock.schedule(Policy.HOLD_MS)
            }
            p.due != null -> clock.schedule(maxOf(0L, p.due - now))
            c.slot !in busySlots -> early(now + Policy.JUDGE_RETRY_MS)
        }
        if (p != null && c.hostMissingSaid && RecorderConnection.service != null) hostBackNow()
        return null
    }

    fun candidateEnded(park: Boolean) {
        val c = current
        if (c != null) parked = if (park && c.started && '?' !in c.sig) Parked(c, now, clock.dueAtOrNull()) else null
        if (!park) parked = null
        current = null
        handler.removeCallbacks(unstarted)
        clock.reset()
    }

    private fun fresh(event: Fresh, at: Long) {
        val c = current ?: return
        if (c.final) say("reopen", VoipOwnersReader.reopenFinalLine())
        c.final = false
        c.probe = false
        c.freshAt = if (c.fresh == null || c.fresh == Fresh.RETRY || c.fresh == Fresh.HOST) at else minOf(at, c.freshAt)
        c.fresh = event
        schedule()
    }

    fun marksChanged() {
        state = state.copy(memo = emptyMap(), sigSeq = state.sigSeq + 1)
        parked = null
        fresh(Fresh.MARKS, now)
    }

    fun tap() {
        val c = current ?: return
        if (c.last == Verdict.NO_CALL_BY_RECORDER_CHECK) {
            c.forceTap = true
            schedule()
        }
    }

    fun hostBackNow() {
        val c = current ?: return
        if (c.answered || c.final || c.fresh == Fresh.HOST) return
        if (c.slot in busySlots) return
        if (c.fresh != null && c.fresh != Fresh.RETRY) return
        fresh(Fresh.HOST, maxOf(now, c.hostBackAt))
    }

    private fun early(at: Long) {
        val c = candidate
        c.earlyAt = minOf(c.earlyAt, at)
        if (c.slowAt == Long.MAX_VALUE) c.slowAt = now + Policy.JUDGE_SLOW_RETRY_MS
        if (state.bucket.nextTokenAt(now) > at) say("token", VoipOwnersReader.budgetSpentLine(state.bucket.nextTokenAt(now) - now))
        schedule()
    }

    private fun due(c: VoipJudgeCandidate): Long {
        val gap = state.lastFStartAtMs?.plus(History.MIN_F_GAP_MS) ?: 0L
        val f = maxOf(c.freshAt, gap)
        if (c.fresh != null && c.fresh != Fresh.HOST) return f
        val special = minOf(c.verifyAt, c.recheckAt, if (c.forceTap) now else Long.MAX_VALUE)
        val early = maxOf(c.earlyAt, state.bucket.nextTokenAt(now))
        val repeat = minOf(special, c.slowAt, early)
        return if (c.fresh == Fresh.HOST) minOf(f, repeat) else repeat
    }

    private fun schedule() {
        val c = current ?: return
        if (c.final) return
        val at = due(c)
        if (at != Long.MAX_VALUE) clock.schedule(maxOf(0L, at - now))
    }

    data class Plan(val tag: Tag, val options: VoipJudgeLookup.Options, val allowed: Boolean)

    /** S3. This is the sole token debit, after host and slot checks. */
    fun start(service: IRecorderService, held: Boolean): Plan? {
        hour()
        val c = candidate
        val key = VoipOwnersReader.slotOf(service) ?: "nul"
        if (c.final) return null
        val entry = if (c.probe && !held && '?' !in c.sig) History.memo(state, c.sig, now) else null
        if (entry == null && due(c) > now) { schedule(); return null }
        if (key in busySlots || busySlots.size >= MAX_LOOKUP_THREADS) {
            c.waiting = key
            say("busy", SafeLine.of(VoipLines.DET_JUDGE_BUSY, Arg.count(c.tries)))
            return null
        }
        val event = c.fresh?.takeUnless { it == Fresh.HOST && (now < c.hostBackAt || now < (state.lastFStartAtMs ?: -5000L) + History.MIN_F_GAP_MS) }
        val verify = c.verifyAt <= now && event == null
        val recheck = c.recheckAt <= now
        val early = event == null && !verify && !recheck && !c.forceTap && now < c.slowAt
        val own = c.own[c.sig]?.takeIf { event == null && c.slot == key && !verify && !c.forceTap }
        if (early) {
            val paid = state.bucket.take(now)
            if (paid == null) { schedule(); return null }
            state = state.copy(bucket = paid)
        }
        val tag = Tag(c.id, c.sig, state.sigSeq, key, event, entry != null, verify, held)
        if (event != null && entry == null) stamp(event)
        if (verify) sayDaily(SafeLine.of(Lines.DET_REC_CHECK_VERIFY))
        val allowed = event != null || verify || held || now >= c.dumpFloorAtMs
        c.started(tag, now)
        c.slot = key
        busySlots += key
        val check = checks.getOrPut(key) { VoipRecorderCheck(record) }
        return Plan(tag, VoipJudgeLookup.Options(c.sig, check, held, verify, own, recheck, entry), allowed)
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
        c.fresh = null
        c.answered = false
        c.probe = false
        c.forceTap = false
        c.earlyAt = Long.MAX_VALUE
        c.last = null
        c.recheckAt = Long.MAX_VALUE
        c.reason = VoipJudgeLookup.whyLine(Policy.JudgeFailure.HOST_NOT_CONNECTED, null)
        slowJudged(LookupKind.NONE, null)
    }

    fun complete(tag: Tag, a: Answer, service: IRecorderService): Pending? {
        busySlots -= tag.slot
        val live = current
        if (live != null && live.waiting != null && live.waiting !in busySlots) {
            live.waiting = null
            clock.schedule(0L)
        }
        count(tag, a)
        val c = live?.takeIf { it.id == tag.candidateId } ?: parked?.candidate?.takeIf { it.id == tag.candidateId }
        if (c == null || c.slot != tag.slot) {
            sayDaily(VoipOwnersReader.staleDropLine(live?.tries ?: 0))
            return null
        }
        val gone = a.read.dead || RecorderConnection.service !== service || !service.asBinder().isBinderAlive
        val pending = Pending(tag, if (gone) a.copyDead() else a)
        if (c !== live) { parked?.pending = pending; return null }
        return pending
    }

    private fun count(tag: Tag, a: Answer) {
        val h = state.hour
        state = state.copy(hour = h.copy(
            owners = h.owners + if (tag.probe || a.contextOnly) 0 else 1,
            dumps = h.dumps + if (a.read.ranDump()) 1 else 0,
            skipped = h.skipped + if (a.read.skipped) 1 else 0,
            telecom = h.telecom + if (a.evidence?.telecomDump == true) 1 else 0,
            polls = h.polls + a.read.polls))
    }

    private fun VoipOwnersReader.Result.ranDump() = dump == VoipOwnersReader.DumpOutcome.ANSWERED ||
        dump == VoipOwnersReader.DumpOutcome.TIMED_OUT || dump == VoipOwnersReader.DumpOutcome.NO_ANSWER

    private fun Answer.copyDead() = Answer(read.copy(dead = true, owners = null), emptySet(), emptySet(), null)

    private fun acceptEpoch(a: Answer): Boolean {
        val end = a.read.epoch
        val old = state.epoch
        if (old != null && end != null && old.nonce == end.nonce && (end.deaths ?: Long.MAX_VALUE) < (old.deaths ?: -1)) return false
        if (old == null && end != null) state = state.copy(epoch = end)
        if (old != null && old != end) {
            state = state.copy(epoch = end, memo = emptyMap())
            parked = null
            candidate.resetEpoch()
            if (end != null && old.nonce == end.nonce && (end.deaths ?: 0) > (old.deaths ?: 0) &&
                now - (state.lastEpochLine ?: -History.MEMO_TTL_MS) >= History.MEMO_TTL_MS) {
                record(SafeLine.of(Lines.DET_JUDGE_EPOCH))
                state = state.copy(lastEpochLine = now)
            }
        }
        return !a.read.crossed
    }

    /** Returns true when a result needs an ordinary policy verdict. */
    fun accept(tag: Tag, a: Answer, held: Boolean): Boolean {
        val c = candidate
        if (tag.verify && a.read.dump == VoipOwnersReader.DumpOutcome.BUSY) c.verifiedOnce = false
        if (a.read.dead) {
            missing(SafeLine.of(VoipLines.DET_JUDGE_NO_ANSWER, Arg.count(c.tries),
                Arg.line(VoipJudgeLookup.whyLine(Policy.JudgeFailure.HOST_NOT_CONNECTED, null)), Arg.ms(Policy.JUDGE_SLOW_RETRY_MS)))
            if (RecorderConnection.service?.let { VoipOwnersReader.slotOf(it) != tag.slot } == true) hostBackNow()
            return false
        }
        if (a.read.answered) { c.hostBackFloorMs = 0; c.hostBackAt = 0 }
        if (!acceptEpoch(a)) {
            fresh(Fresh.EPOCH, now)
            return false
        }
        if (tag.probe) {
            if (a.memoHit && state.sigSeq == tag.seq && !held && c.fresh == Fresh.NEW) {
                c.final = true
                c.answered = true
                c.fresh = null
                c.last = Verdict.NOT_ON_ALLOW_LIST
                c.reason = VoipJudgeLookup.whyLine(null, c.last)
                state.memo[c.sig]?.let { state = History.put(state, c.sig, it) }
            } else { c.probe = false; schedule() }
            return false
        }
        if (a.dumpDeferred) {
            c.slowAt = maxOf(now, c.dumpFloorAtMs)
            // Without reusable owners a due Telecom recheck needs this same dump.
            // Leaving its deadline in the past would immediately repost the lookup.
            if (c.recheckAt <= now) c.recheckAt = c.slowAt
            say("floor", VoipOwnersReader.dumpFloorLine(c.slowAt - now))
            schedule()
            return false
        }
        if (a.read.ranDump()) c.recordDump(a.note.kind, now)
        if (a.read.contradicted && !c.contradicted) {
            c.contradicted = true
            sayDaily(SafeLine.of(Lines.DET_REC_CHECK_CONTRADICTED))
        }
        if (a.read.dump == VoipOwnersReader.DumpOutcome.TIMED_OUT || a.read.dump == VoipOwnersReader.DumpOutcome.BUSY)
            say("hung", VoipOwnersReader.hostHungLine())
        if (a.evidence?.telecomGateUnread == true) say("gate", VoipOwnersReader.telGateUnreadLine(c.tries))
        if (a.evidence?.rechecked == true) c.rechecks++
        return true
    }

    fun sayOwners(line: SafeLine) { candidate.ownersGate.admit(line)?.let(::sayDaily) }

    fun verdict(tag: Tag, a: Answer, verdict: Verdict?, pair: Boolean, held: Boolean): Policy.JudgeNext {
        val c = candidate
        val stable = state.sigSeq == tag.seq && '?' !in tag.sig
        if (!stable) say("unstable", VoipOwnersReader.unstableLine(c.tries))
        val settled = stable && a.complete && a.evidence?.marksRead == true && a.owners != null && !a.contextOnly
        if (stable && a.complete && a.owners != null) c.remember(tag, a)
        c.last = verdict
        c.answered = verdict != null
        c.fastTries++
        val failure = if (verdict == null) Policy.JudgeFailure.NO_ANSWER else null
        c.reason = VoipJudgeLookup.whyLine(failure, verdict)
        val next = Policy.afterJudge(failure, verdict, pair, c.fastTries, retryAvailable = tag.fresh != null && tag.fresh != Fresh.RETRY, settled = settled)
        if (next == Policy.JudgeNext.STARTED) return next
        if (c.fresh != null) { schedule(); return Policy.JudgeNext.RETRY_AFTER_LOOKUP }
        if (next == Policy.JudgeNext.FINAL) {
            c.final = true
            val epoch = a.read.epoch
            if (epoch?.deaths != null) state = History.put(state, tag.sig, History.MemoEntry(a.players.intersect(a.recorders), epoch, now))
            return next
        }
        if (held && !tag.tap && a.read.skipped) c.forceTap = true
        c.recheckAt = when {
            verdict != Verdict.NO_TELECOM_CALL || c.rechecks >= 2 || a.evidence?.telecomDump == true && !a.evidence.rechecked -> Long.MAX_VALUE
            c.rechecks == 0 -> c.formed + VoipJudgeCandidate.UNSTARTED_MS
            a.evidence?.rechecked == true -> now + Policy.JUDGE_SLOW_RETRY_MS
            else -> c.recheckAt
        }
        if (failure != null) {
            val delay = if (next == Policy.JudgeNext.RETRY_LATER) maxOf(Policy.JUDGE_RETRY_MS,
                (state.lastFStartAtMs ?: now) + History.MIN_F_GAP_MS - now) else maxOf(Policy.JUDGE_SLOW_RETRY_MS, c.dumpFloorAtMs - now)
            say("failure", SafeLine.of(VoipLines.DET_JUDGE_NO_ANSWER, Arg.count(c.tries), Arg.line(c.reason), Arg.ms(delay)))
        }
        if (next == Policy.JudgeNext.RETRY_LATER) {
            if (failure != null) fresh(Fresh.RETRY, now + Policy.JUDGE_RETRY_MS) else early(now + Policy.JUDGE_RETRY_MS)
        } else slowJudged(kind(c, a, pair), a.note.answerKey(failure, verdict))
        return next
    }

    private fun kind(c: VoipJudgeCandidate, a: Answer, pair: Boolean): LookupKind = when {
        c.last == Verdict.NO_CALL_BY_RECORDER_CHECK -> LookupKind.LIVE
        c.last == null -> a.note.kind
        c.sig in c.own || !pair || c.last == Verdict.CARRIER_CALL || c.last == Verdict.MODE_IS_NOT_NORMAL ||
            c.last == Verdict.CALL_ALREADY_ACTIVE -> LookupKind.CONTEXT
        else -> a.note.kind
    }

    private fun slowJudged(kind: LookupKind, key: String?) {
        val c = candidate
        val paced = Policy.afterSlowJudge(c.pacer, kind, key, c.gapResets)
        val dump = kind == LookupKind.DUMP || kind == LookupKind.DUMP_NO_ANSWER
        if (!dump) c.pacer = paced.pacer
        if (!dump && paced.usedReset) c.gapResets++
        val delay = if (dump) maxOf(Policy.JUDGE_SLOW_RETRY_MS, c.dumpFloorAtMs - now) else paced.delayMs
        c.slowAt = now + delay
        if (Policy.logSlowCheck(c.tries)) sayDaily(VoipOwnersReader.slowLine(c.tries, c.reason, kind, delay))
        schedule()
    }

    companion object {
        const val FLAP_COALESCE_MS = 10_000L
        const val MAX_LOOKUP_THREADS = 8
    }
}
