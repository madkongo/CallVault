/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.StoppedReturnPolicy

/**
 * The call watch's pure core (design 2026-12-10 §5.3–§5.5, §5.8). Pushed call states come in through [onPush]; the app's life through
 * [onAppDied] / [onAppSign] / [onAppSession] / [noteDecision]. Every decision is one always-on line (`CW_*`, closed words, no number).
 *
 * One episode = from the first start edge on any registration to its end (§5.3 M4). At the start edge the core runs the decide steps 1–7
 * of §5.4 once; the app alive at the edge always wins (no timeout hands a live app's call to the watch). Every call leaves one [CallRecord],
 * which is what the notice (§5.8) counts. Thread-safe: every entry point is synchronized on the core.
 */
class CallWatch(
    private val env: WatchEnv,
    private val cellOf: () -> CellRead,
    private val log: CallWatchLog,
    private val capture: WatchCapture = WatchCapture.NoCapture,
    private val newId: () -> String = { java.lang.Long.toHexString(java.security.SecureRandom().nextLong()) },
) {
    /** Where a call ended up, for the notice (§5.8). */
    enum class Outcome { RECORDED, SKIPPED, APP, MISSED, COUNT_CALL, COUNT_CELL, NOT_COVERED, OPEN }

    data class CallRecord(val wall: Long, val verdict: String, val outcome: Outcome, val reason: String, val sub: Int?)

    private class Episode(val no: Int, val startAt: Long, val startWall: Long) {
        var incoming: Boolean? = null
        var subId: Int? = null
        var verdict = ""
        var outcome = Outcome.OPEN
        var reason = ""
        var waitingForApp = false
        var appSession = false
        var decision: AppDecision? = null
        var pendingAnswer = false
        var sawPrecise = false
        var flags: Set<String> = emptySet()
        var plainIdle = false
        var sessionId: String? = null
        var lastPushAt = startAt
        var endRule: CarrierEndRule? = null
        val preciseRegs = mutableSetOf<String>()
        val preciseIdle = mutableSetOf<String>()
    }

    private var policy: CallWatchPolicy? = null
    private var spares = 0
    private var procVisible = false
    private var uidObserverOk = false
    private var deathAt: Long? = null
    private var deathVerdict: StoppedReturnPolicy.Verdict? = null
    private var lastAppSignAt: Long? = null
    private var episode: Episode? = null
    private var episodes = 0
    private var voipSeen = false
    /** Called (under the core's lock) when a session enters ENDING, so the host polls once a second from now on. */
    @Volatile var onEnding: () -> Unit = {}
    private val records = ArrayDeque<CallRecord>()
    private val skips = sortedMapOf<String, Int>()
    /** ENDED sessions waiting for adoption (slice 4), newest last; `discard` marks an app SKIP (§5.4). */
    private val ended = ArrayDeque<CallWatchSessions.Session>()
    private val discarded = mutableSetOf<String>()

    /** Set when the package is really gone (§5.4 step 3): the host disarms and exits. */
    @Volatile var exitRequested = false
        private set

    // ---- arming (§5.6) ----

    @Synchronized
    fun arm(policy: CallWatchPolicy, spareCount: Int, procVisibleNow: Boolean) {
        this.policy = policy
        spares = spareCount
        procVisible = procVisibleNow
        lastAppSignAt = env.elapsed()
        log.add("CW_ARM spares=$spareCount proc_visible=${yn(procVisibleNow)} policy_v=${CallWatchPolicy.VERSION}")
    }

    /**
     * Disarms: no new call is decided or captured. A live session is either left to end itself on its own rule ([keepLive], the switch
     * turned off: design §5.18, review M2), which keeps its episode so its IDLE still ends it, and answers true; or stopped by its own id.
     * Without a kept live session the open episode is closed (review M3): its IDLE may never come (the registrations go), and a stale
     * episode would swallow the next call's start edge after a re-arm.
     */
    @Synchronized
    fun disarm(why: String, keepLive: Boolean = false): Boolean {
        policy = null
        spares = 0
        val ep = episode
        val live = ep?.sessionId
        if (live != null && keepLive) {
            log.add("CW_DISARM why=${word(why)} live=kept")
            return true
        }
        if (live != null) stopOwn(live, "disarm_${word(why)}")
        ep?.let { closeEpisode(it, "disarm") }
        log.add("CW_DISARM why=${word(why)}")
        return false
    }

    @Synchronized fun isArmed(): Boolean = policy != null

    @Synchronized fun setUidObserver(ok: Boolean) { uidObserverOk = ok }

    @Synchronized fun setSpares(n: Int) { spares = n }

    // ---- the app's life (§5.4 step 6, r4 M1) ----

    /** Any sign the app is alive: a uid-active callback (stamped before the echo filter) or any binder call from the app's uid. */
    @Synchronized fun onAppSign() { lastAppSignAt = env.elapsed() }

    /** The app's provider binder died. [verdict] is the stopped verdict for this death (or null until it is known, see [onDeathVerdict]). */
    @Synchronized
    fun onAppDied(verdict: StoppedReturnPolicy.Verdict? = null) {
        deathAt = env.elapsed()
        deathVerdict = verdict
        val ep = episode ?: return
        if (!ep.waitingForApp || ep.appSession || ep.sessionId != null) return
        when (ep.decision) {
            AppDecision.SKIP -> settle(ep, "SKIP_APP_DECIDED", Outcome.SKIPPED)
            AppDecision.DEFER_ANSWER -> { ep.pendingAnswer = true; log.add("CW_DECIDE WAIT_ANSWER at=app_death") }
            else -> decide(ep, at = "app_death")
        }
    }

    @Synchronized fun onDeathVerdict(verdict: StoppedReturnPolicy.Verdict?) { deathVerdict = verdict }

    /** The app started its own capture (startRecording*, handoff or VoIP): the call is the app's. */
    @Synchronized
    fun onAppSession() {
        lastAppSignAt = env.elapsed()
        episode?.let { it.appSession = true }
    }

    @Synchronized
    fun noteDecision(decision: AppDecision?) {
        lastAppSignAt = env.elapsed()
        val ep = episode ?: return
        ep.decision = decision
        log.add("CW_OWNER decision=${decision?.name ?: "unknown"}")
    }

    // ---- pushes (§5.3, §5.4, §5.5) ----

    @Synchronized
    fun onPush(push: CallPush, initial: Boolean = false) {
        if (initial) {
            log.add("CW_REG proof=cb reg=${word(push.reg)} state=${push.edge.name.lowercase()}")
            return
        }
        val edge = push.edge
        var ep = episode
        ep?.lastPushAt = env.elapsed()
        // §5.5: a new start edge while the session is ENDING is a new call: the old session stops now, the new call is decided afresh.
        if (ep != null && ep.endRule != null && edge.isStart) {
            ep.sessionId?.let { stopOwn(it, "new_edge") }
            closeEpisode(ep, "new_edge")
            ep = null
        }
        if (edge.precise) ep?.preciseRegs?.add(push.reg)
        when {
            edge.isStart && ep == null -> {
                ep = Episode(++episodes, env.elapsed(), env.wall())
                episode = ep
                noteEdge(ep, push)
                log.add("CW_CALL edge=${edge.name.lowercase()} reg=${word(push.reg)} dir=${dir(ep.incoming)} num=${if (push.hasNumber) "masked" else "none"}")
                decide(ep, at = "edge")
            }
            ep == null -> Unit
            edge.isIdle -> onIdle(ep, push)
            else -> {
                // A non-IDLE push of the same call during ENDING (a hold resumed, call waiting answered): back to RECORDING.
                if (ep.endRule != null) { ep.endRule = null; log.add("CW_END cancelled=push") }
                noteEdge(ep, push)
                laterEdge(ep, edge)
            }
        }
    }

    private fun noteEdge(ep: Episode, push: CallPush) {
        if (push.edge.precise) { ep.sawPrecise = true; ep.preciseIdle.remove(push.reg) }
        if (ep.incoming == null) push.edge.incoming?.let { ep.incoming = it }
        if (push.reg != DEFAULT_REG && push.subId != null) ep.subId = push.subId
        else if (ep.subId == null && push.subId != null) ep.subId = push.subId
    }

    private fun laterEdge(ep: Episode, edge: Edge) {
        noteAppCapture(ep)
        if (ep.pendingAnswer && (edge == Edge.PRECISE_ACTIVE || (edge == Edge.PLAIN_OFFHOOK && !ep.sawPrecise))) {
            ep.pendingAnswer = false
            answerStart(ep, at = if (edge == Edge.PRECISE_ACTIVE) "answer" else "offhook answer_signal=none")
            return
        }
        // r4 M4: an APP_ALIVE episode the app has not taken: re-run step 6 at each later edge; a trusted false is a provable death.
        if (ep.waitingForApp && !ep.appSession && ep.sessionId == null &&
            ep.decision != AppDecision.SKIP && ep.decision != AppDecision.OFFER &&
            (edge == Edge.PLAIN_OFFHOOK || edge == Edge.PRECISE_ACTIVE)
        ) {
            if (procVisible && env.mainRunning() == false) decide(ep, at = "proc_gone")
        }
    }

    /**
     * Record-from-answer (review H1): D0 runs again at the answer edge. The app may have come back while the call rang (the PHONE_STATE
     * broadcast cold-starts it) and opened its own capture (daemon or handoff): that call is the app's, and its own path runs as today.
     */
    private fun answerStart(ep: Episode, at: String) {
        if (ep.appSession) return settle(ep, "APP_OWNS", Outcome.APP)
        appAlive()?.let { alive ->
            ep.verdict = alive
            ep.waitingForApp = true
            log.add("CW_DECIDE $alive at=answer")
            return
        }
        startCapture(ep, at)
    }

    private fun onIdle(ep: Episode, push: CallPush) {
        if (push.edge == Edge.PLAIN_IDLE) ep.plainIdle = true
        if (push.edge == Edge.PRECISE_IDLE) {
            ep.preciseIdle.add(push.reg)
            if (!ep.preciseIdle.containsAll(ep.preciseRegs)) return
        }
        val id = ep.sessionId
        if (id == null) return endEpisode(ep)
        if (ep.endRule == null) {
            // §5.5: IDLE puts the session in ENDING; it stops on the carrier quiet rule, never on one read.
            ep.endRule = CarrierEndRule(env.elapsed(), ep.startAt, CarrierEndRule.Cause.IDLE)
            capture.note(id, mapOf("idle_at" to env.wall().toString()))
            log.add("CW_END ending=idle")
            onEnding()
        }
    }

    /**
     * Once a second while a session is ENDING, once a minute while it records (backstop and 4 h cap). [audioMode] and [telecomUp] are the
     * carrier reads (null = unreadable); the episode's own pushed state is the third signal.
     */
    @Synchronized
    fun tick(audioMode: Int?, telecomUp: Boolean?, voipCall: Boolean = false) {
        val ep = episode ?: return
        val id = ep.sessionId ?: return
        val now = env.elapsed()
        var rule = ep.endRule
        if (rule == null) {
            if (now - ep.startAt >= CarrierEndRule.MAX_LEN_MS) return finishSession(ep, id, "max_len", "cap", 0)
            if (now - ep.lastPushAt < CarrierEndRule.BACKSTOP_MS) return
            rule = CarrierEndRule(now, ep.startAt, CarrierEndRule.Cause.BACKSTOP).also { ep.endRule = it }
            log.add("CW_END ending=backstop")
            onEnding()
        }
        // After a pushed IDLE the episode's own state is "down" (a later non-IDLE push cancels ENDING); after the backstop it is stale.
        val telephonyUp: Boolean? = if (rule.cause == CarrierEndRule.Cause.IDLE) false else null
        // r4 M2 (review H5): a VoIP call (audio mode 3, or Telecom in a call that is not a managed one) never keeps a carrier session; it is only seen.
        if (audioMode == 3 || voipCall) voipSeen = true
        when (val v = rule.onPoll(CarrierEndRule.Poll(now, telephonyUp, CarrierEndRule.modeUp(audioMode), telecomUp))) {
            CarrierEndRule.Verdict.Keep -> Unit
            is CarrierEndRule.Verdict.Stop -> {
                // §7(a): the quiet tail after the hang-up, on elapsedRealtime (a wall-clock change cannot touch it), for the app's trim.
                if (v.cause == "idle") capture.note(id, mapOf("tail_ms" to (now - rule.enteredAt).toString()))
                finishSession(ep, id, v.cause, v.confirm, v.quietS, rule.nullsField())
            }
        }
    }

    @Synchronized fun ending(): Boolean = episode?.endRule != null

    private fun finishSession(ep: Episode, id: String, cause: String, confirm: String, quietS: Long, nulls: String = "") {
        log.add("CW_END cause=$cause quiet_s=$quietS confirm=$confirm end_nulls=${nulls.ifEmpty { "none" }} voip_seen=${if (voipSeen) 1 else 0}")
        stopOwn(id, cause)
        closeEpisode(ep, cause)
    }

    private fun closeEpisode(ep: Episode, cause: String) {
        if (episode === ep) episode = null
        log.add("CW_END no=${ep.no} closed=${word(cause)}")
    }

    /** A capture this episode did not start is the app's: the call is the app's (r4 M4), whichever start path it took. */
    private fun noteAppCapture(ep: Episode) {
        if (ep.sessionId == null && !ep.appSession && env.recorderBusy()) ep.appSession = true
    }

    private fun endEpisode(ep: Episode) {
        noteAppCapture(ep)
        ep.sessionId?.let { stopSession(it, "idle") }
        if (ep.outcome == Outcome.OPEN) {
            when {
                ep.pendingAnswer -> settle(ep, "NOT_ANSWERED", Outcome.SKIPPED)
                ep.appSession || ep.decision == AppDecision.SKIP || ep.decision == AppDecision.OFFER -> settle(ep, ep.verdict, Outcome.APP)
                ep.waitingForApp -> { log.add("CW_DECIDE APP_ALIVE_UNRECORDED"); settle(ep, "APP_ALIVE_UNRECORDED", Outcome.MISSED) }
                else -> settle(ep, ep.verdict.ifEmpty { "NO_DECISION" }, Outcome.MISSED)
            }
        }
        log.add("CW_END no=${ep.no} cause=idle verdict=${ep.verdict} outcome=${ep.outcome.name.lowercase()} decision=${ep.decision?.name ?: "none"}")
        episode = null
    }

    // ---- decide (§5.4 steps 1–7) ----

    private fun decide(ep: Episode, at: String) {
        val cell = effectiveCell()
        when (cell.cell) {
            WatchCell.NOT_COVERED -> return settle(ep, "NOT_COVERED(${cell.reason})", Outcome.NOT_COVERED)
            WatchCell.COUNT_ONLY -> return settle(ep, "SKIP_CELL(${cell.reason})", Outcome.COUNT_CELL)
            WatchCell.RECORD -> Unit
        }
        val p = policy ?: return settle(ep, "SKIP_DISARMED", Outcome.MISSED)
        if (spares <= 0) return settle(ep, "NO_SPARE", Outcome.MISSED)
        when (env.pkg()) {
            PkgState.UNINSTALLED -> { exitRequested = true; return settle(ep, "SKIP_UNINSTALLED", Outcome.SKIPPED) }
            PkgState.UNREADABLE -> return settle(ep, "PKG_UNREADABLE", Outcome.COUNT_CALL)
            PkgState.APK_MOVED -> {
                log.add("CW_DECIDE APK_MOVED")
                if (cell.needsScrcpy) return settle(ep, "APK_MOVED", Outcome.COUNT_CALL)
            }
            PkgState.PRESENT -> Unit
        }
        when (env.isStopped()) {
            false -> Unit
            null -> return settle(ep, "SKIP_STOPPED_UNKNOWN", Outcome.MISSED)
            true -> {
                // Not stopped at the death but stopped now: someone stopped the dead app (row 6).
                val cached = if (deathVerdict == StoppedReturnPolicy.Verdict.NOT_STOPPED) StoppedReturnPolicy.Verdict.STOPPED_AFTER_KILL else deathVerdict
                val skip = if (deathAt == null) "SKIP_STOPPED_UNKNOWN" else StoppedMap.skip(cached)
                if (skip != null) return settle(ep, skip, if (skip == "SKIP_STOPPED_UNKNOWN") Outcome.MISSED else Outcome.SKIPPED)
            }
        }
        if (!p.recordingOn) return settle(ep, "SKIP_RULE(off)", Outcome.SKIPPED)
        ep.flags = flagsFor(p, ep.incoming, ep.decision)
        when (val alive = appAlive()) {
            null -> Unit
            else -> {
                ep.verdict = alive
                ep.waitingForApp = true
                log.add("CW_DECIDE $alive at=$at")
                return
            }
        }
        ep.waitingForApp = false
        if (p.fromAnswer && at != "answer" && ep.decision != AppDecision.RECORDING) {
            ep.pendingAnswer = true
            ep.verdict = "WAIT_ANSWER"
            log.add("CW_DECIDE WAIT_ANSWER at=$at")
            return
        }
        startCapture(ep, at)
    }

    /** Step 6: null = provably dead; otherwise the word that keeps the watch out (the app's own path runs exactly as today). */
    private fun appAlive(): String? {
        var running = env.mainRunning()
        if (running == false && !procVisible) {
            log.add("CW_DECIDE PROC_HIDDEN")
            running = null
        }
        return when (running) {
            true -> "APP_ALIVE"
            false -> null
            null -> {
                val died = deathAt
                when {
                    !uidObserverOk -> "PROC_UNREADABLE"
                    died == null -> "PROC_UNREADABLE"
                    (lastAppSignAt ?: Long.MIN_VALUE) < died -> null
                    else -> "APP_ALIVE"
                }
            }
        }
    }

    private fun startCapture(ep: Episode, at: String) {
        val decisionWord = ep.decision?.name ?: "none"
        if (!capture.enabled) {
            log.add("CW_DECIDE COUNT_ONLY why=slice1 at=$at decision=$decisionWord")
            return settle(ep, "COUNT_ONLY(slice1)", Outcome.COUNT_CELL)
        }
        val id = newId()
        when (capture.start(id, ep.incoming, ep.flags)) {
            WatchCapture.Claim.STARTED -> {
                ep.sessionId = id
                voipSeen = false // fix round 2: per session, never carried into a later call's CW_END
                spares = (spares - 1).coerceAtLeast(0)
                capture.note(id, mapOf(
                    "start_wall" to ep.startWall.toString(), "dir" to dir(ep.incoming), "sub" to (ep.subId?.toString() ?: "unknown"),
                    "flags" to ep.flags.joinToString(",").ifEmpty { "none" }, "decision" to (ep.decision?.name ?: "none"), "at" to at,
                ))
                log.add("CW_START at=$at decision=$decisionWord flags=${ep.flags.joinToString(",").ifEmpty { "none" }}")
                settle(ep, "RECORD", Outcome.RECORDED)
            }
            WatchCapture.Claim.APP_OWNS -> settle(ep, "APP_OWNS", Outcome.APP)
            WatchCapture.Claim.LATCH_BUSY -> settle(ep, "LATCH_BUSY", Outcome.MISSED)
            WatchCapture.Claim.NO_SPARE -> settle(ep, "NO_SPARE", Outcome.MISSED)
            WatchCapture.Claim.FAILED -> settle(ep, "CAPTURE_FAILED", Outcome.MISSED)
        }
    }

    private fun settle(ep: Episode, verdict: String, outcome: Outcome) {
        ep.verdict = verdict
        ep.outcome = outcome
        ep.waitingForApp = false
        if (outcome != Outcome.RECORDED && outcome != Outcome.APP) skips[verdict] = (skips[verdict] ?: 0) + 1
        records.addLast(CallRecord(ep.startWall, verdict, outcome, verdict, ep.subId))
        while (records.size > MAX_RECORDS) records.removeFirst()
        log.add("CW_DECIDE $verdict outcome=${outcome.name.lowercase()}")
    }

    private fun effectiveCell(): CellRead {
        val c = cellOf()
        return if (c.cell == WatchCell.RECORD && !capture.enabled) c.copy(cell = WatchCell.COUNT_ONLY, reason = "slice1") else c
    }

    // ---- sessions (§5.5 scoped stops, §5.7 step 1) ----

    /** The live watch session, if any: owner=recorder until it has ENDED (r4 D7, never adopted live). */
    @Synchronized
    fun liveSession(): CallWatchSessions.Session? = episode?.let { ep ->
        ep.sessionId?.let { CallWatchSessions.Session(it, if (ep.endRule != null) CallWatchSessions.State.ENDING else CallWatchSessions.State.RECORDING) }
    }

    @Synchronized
    fun sessions(): List<CallWatchSessions.Session> = listOfNotNull(liveSession()) + ended

    /** Stops the live session [id] only; false for any other id (the caller refuses and logs it). */
    @Synchronized
    fun stopOwn(id: String, cause: String): Boolean {
        val ep = episode ?: return false
        if (ep.sessionId != id) return false
        stopSession(id, cause)
        ep.sessionId = null
        return true
    }

    /** The app skipped the call the live session records (§5.4): the recorder stops its own session and marks it `discard`. */
    @Synchronized
    fun discard(id: String): Boolean {
        if (liveSession()?.id != id) return false
        discarded += id
        log.add("CW_LATE_SKIP")
        return stopOwn(id, "app_skip")
    }

    @Synchronized fun isDiscarded(id: String): Boolean = id in discarded

    /**
     * The capture worker could not start the capture [capture.start] had accepted (review H4): the call is missed, never "recorded". The
     * session is dropped before anything can adopt it (its spare holds no call audio), the call's record becomes CAPTURE_FAILED, and the
     * cause is logged. A report for any other id changes nothing.
     */
    @Synchronized
    fun onCaptureFailed(id: String, why: String) {
        val ep = episode?.takeIf { it.sessionId == id }
        val wasEnded = ended.removeAll { it.id == id }
        if (ep == null && !wasEnded) return
        log.add("CW_START result=failed why=${word(why)}")
        if (ep != null) {
            ep.sessionId = null
            ep.endRule = null
            spares += 1
            val at = records.indexOfLast { it.wall == ep.startWall && it.outcome == Outcome.RECORDED }
            if (at >= 0) records.removeAt(at)
            settle(ep, "CAPTURE_FAILED", Outcome.MISSED)
        }
    }

    /** The app confirmed it has taken the ENDED session [id] (§5.7 step 5, review H6): the core stops listing it. */
    @Synchronized
    fun forgetEnded(id: String) {
        if (ended.removeAll { it.id == id }) log.add("CW_ADOPT released=1")
    }

    private fun stopSession(id: String, cause: String) {
        capture.note(id, mapOf("end_wall" to env.wall().toString(), "end_cause" to word(cause), "discard" to if (id in discarded) "1" else "0"))
        capture.stop(id, cause)
        ended.addLast(CallWatchSessions.Session(id, CallWatchSessions.State.ENDED))
        while (ended.size > MAX_ENDED) ended.removeFirst()
        log.add("CW_END cause=${word(cause)} session=ended")
    }

    // ---- read side ----

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(
        armed = policy != null, spares = spares, procVisible = procVisible, uidObserver = uidObserverOk, cell = effectiveCell(),
        records = records.toList(), skips = skips.toMap(), open = episode != null,
    )

    data class Snapshot(
        val armed: Boolean, val spares: Int, val procVisible: Boolean, val uidObserver: Boolean, val cell: CellRead,
        val records: List<CallRecord>, val skips: Map<String, Int>, val open: Boolean,
    )

    companion object {
        const val DEFAULT_REG = "default"
        const val MAX_RECORDS = 20
        const val MAX_ENDED = 8

        private fun yn(b: Boolean) = if (b) "yes" else "no"
        private fun dir(incoming: Boolean?) = when (incoming) { true -> "in"; false -> "out"; null -> "unknown" }
        private fun word(s: String) = s.filter { it.isLetterOrDigit() || it == '_' }.take(24).ifEmpty { "none" }

        /** Step 5 (§5.6): what the recorder can judge without a number. */
        fun flagsFor(p: CallWatchPolicy, incoming: Boolean?, decision: AppDecision?): Set<String> {
            val out = mutableSetOf<String>()
            val autoOff = when (incoming) { true -> !p.autoIncoming; false -> !p.autoOutgoing; null -> !p.autoIncoming || !p.autoOutgoing }
            if (autoOff || decision == AppDecision.OFFER) out += "ask"
            val rule = when (incoming) { true -> p.numberRuleIncoming; false -> p.numberRuleOutgoing; null -> p.numberRuleIncoming || p.numberRuleOutgoing }
            if (rule) out += "rules_pending"
            return out
        }
    }
}
