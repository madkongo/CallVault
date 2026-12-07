/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * The daemon's answer to the app process dying while it records (2026-11-22).
 *
 * The start-of-process hand-over rides on the activity manager's "uid became active" event. That event does not fire
 * when the app's uid never went idle: on the OnePlus 9 the `:drive` process stayed alive, the main process was killed
 * and restarted for a service, and no hand-over ever came, so the restarted app killed the recording daemon. The
 * daemon therefore also watches the app's provider binder and, when it dies while recording, delivers again (a
 * delivery starts the app's process itself). Only while recording: an idle daemon must not restart an app the user
 * stopped.
 */
object AppDeathRedelivery {

    private val FIRST_DELAYS_MS = longArrayOf(1_000L, 2_000L, 2_000L)

    /** After the quick retries, a still-unclaimed recording is offered the binder again at this gap. */
    const val PERIODIC_GAP_MS = 15_000L

    /** Total attempts per death (3 quick, then periodic): about two minutes, then the daemon stops asking. */
    const val MAX_ATTEMPTS = 9

    /** App deaths per recording session that may each restart the app; beyond it an OEM killer / crash loop is left alone. */
    const val MAX_CYCLES = 3

    /** Two deaths closer than this count as one loop, not as a new cycle. */
    const val MIN_CYCLE_GAP_MS = 10_000L

    /**
     * Milliseconds to wait before attempt [attempt] (0-based), or null to stop. [clientSeen] is true once any app call
     * reached this daemon's binder since the death: the app holds it, whatever the provider's reply said ("delivered"
     * only means the provider replied; the app may have refused the binder).
     */
    fun nextDelayMs(attempt: Int, recording: Boolean, clientSeen: Boolean): Long? = when {
        !recording -> null
        clientSeen -> null
        attempt >= MAX_ATTEMPTS -> null
        attempt < FIRST_DELAYS_MS.size -> FIRST_DELAYS_MS[attempt]
        else -> PERIODIC_GAP_MS
    }

    /** Whether this death may start another re-delivery cycle (each one restarts the app's process). */
    fun mayStartCycle(cyclesSoFar: Int, sinceLastCycleMs: Long?): Boolean =
        cyclesSoFar < MAX_CYCLES && (sinceLastCycleMs == null || sinceLastCycleMs >= MIN_CYCLE_GAP_MS)

    /** The uid observer is subscribed to "active" only, but its transaction code must say so; unknown code = accept as before. */
    fun isActiveTransaction(code: Int, activeCode: Int?): Boolean = activeCode == null || code == activeCode

    /**
     * Whether to deliver to the app at all. A force-stopped app is left stopped: the user stopped it on purpose, and a
     * delivery would reopen it. An unreadable state is not "stopped" (the daemon cannot tell; it logs that).
     */
    fun mayDeliver(packageStopped: Boolean?): Boolean = packageStopped != true

    /** android.content.pm.ApplicationInfo.FLAG_STOPPED, the fallback when `isPackageStoppedForUser` is missing. */
    const val FLAG_STOPPED = 1 shl 21

    // ---- G07-D (W3-G07 §5.2): the idle branch, an app that died while no call is recorded ----

    /** The first look after an idle death: above the measured 1 to 11 s in which Android restarts the keep-alive by itself. */
    const val IDLE_RETURN_MS = 30_000L

    /** How long after a delivery the process is read again. */
    const val IDLE_VERIFY_MS = 30_000L

    /** Waits after the first and the second unanswered delivery; a third unanswered one ends this death. */
    private val IDLE_GAPS_MS = longArrayOf(5 * 60_000L, 30 * 60_000L)

    /** Deliveries for one idle death. */
    const val IDLE_MAX_PER_DEATH = 3

    /**
     * Deliveries in any rolling 24 hours (BabApps #533). It was 12 for the whole recorder lifetime, which stops a long-lived recorder from
     * returning the app for good after a few days of a daily killer. The phone-kill returns have their own, smaller cap
     * ([StoppedReturnPolicy.MAX_RETURNS_PER_DAY]); the app tells every stand-down.
     */
    const val IDLE_MAX_PER_DAY = 12

    /** What one look at an idle death decides, in the order the reads are made. */
    enum class IdleVerdict {
        /** A newer death took over. */
        SUPERSEDED,

        /** A recording runs: the orphan watch owns it, the idle branch drops itself. */
        RECORDING,

        /** The app's main process is running: nothing to do (done). */
        RUNNING,

        /** The process list could not be read: unknown is "running", no delivery. */
        PROC_UNREADABLE,

        /** Force-stopped: left stopped (item 115). Only a RUNNING process with the flag reads this now; an absent one goes through [StoppedReturnPolicy]. */
        STOPPED,

        /** BabApps #533: stopped, and the exit record says the user (or a cause we cannot place) did it: left stopped. */
        STOPPED_BY_USER,

        /** BabApps #533: stopped, and the exit record could not be read or found: left stopped. */
        STOPPED_CAUSE_UNKNOWN,

        /** BabApps #533: the flag was not set when the app died, so someone stopped the dead app: left stopped. */
        STOPPED_AFTER_KILL,

        /** BabApps #533: the phone closed the app and left it stopped: a delivery is due. */
        DELIVER_OEM,

        /** BabApps #533: the Shizuku host brings back only after a phone kill; this death was not one. */
        LEAVE_ALONE,

        /** The stopped state could not be read: no delivery. */
        STOPPED_UNKNOWN,

        CAP_DEATH,

        /** Too many deliveries in the last 24 hours (for the phone-kill returns, [StoppedReturnPolicy.MAX_RETURNS_PER_DAY] of them). */
        CAP_DAY,
        DELIVER,
    }

    /**
     * The §5.2 rules as one pure function. [mainRunning] and [stopped] null = unreadable; each unreadable answer ends in "no delivery",
     * never in "deliver". [apkGone] lets a running app still get ONE delivery (§2.11). The reads are positive: a delivery needs the generation current, no recording, the main process absent AND the
     * stopped state read as false.
     */
    fun idleVerdict(
        current: Boolean, recording: Boolean, mainRunning: Boolean?, stopped: Boolean?, deliveriesThisDeath: Int, deliveriesLastDay: Int,
        apkGone: Boolean = false,
    ): IdleVerdict = when {
        !current -> IdleVerdict.SUPERSEDED
        recording -> IdleVerdict.RECORDING
        mainRunning == null -> IdleVerdict.PROC_UNREADABLE
        // G04-D2 §2.11: this recorder's APK is gone (an install-over) and the running main process is a NEW one that was never handed this binder:
        // one delivery per death, every other rule below still applies (stopped, caps). After it, a running app ends the death as before.
        mainRunning && !(apkGone && deliveriesThisDeath == 0) -> IdleVerdict.RUNNING
        stopped == true -> IdleVerdict.STOPPED
        stopped == null -> IdleVerdict.STOPPED_UNKNOWN
        deliveriesThisDeath >= IDLE_MAX_PER_DEATH -> IdleVerdict.CAP_DEATH
        deliveriesLastDay >= IDLE_MAX_PER_DAY -> IdleVerdict.CAP_DAY
        else -> IdleVerdict.DELIVER
    }

    /** The wait after delivery number [deliveriesMade] (1-based) found the process still absent, or null when the death is used up. */
    fun idleGapAfterMs(deliveriesMade: Int): Long? = IDLE_GAPS_MS.getOrNull(deliveriesMade - 1)
}

/**
 * The daemon finishing a recording itself once the app that owned it is gone and the call is over, so the muxer
 * trailer is written and the file is playable (a SIGTERM would leave it unfinalised). Conservative: never while a call
 * audio mode is up, and never when the audio mode cannot be read.
 */
class OrphanSelfStop(private val quietMs: Long = QUIET_MS) {
    enum class Decision { IDLE, WAIT, UNREADABLE, STOP }

    private var noCallSince: Long? = null

    /** One poll. [clientAttached]: an app call reached this daemon since the app's death. [callUp] null = unreadable. */
    fun onPoll(nowMs: Long, recording: Boolean, clientAttached: Boolean, callUp: Boolean?): Decision {
        if (!recording || clientAttached) { noCallSince = null; return Decision.IDLE }
        if (callUp == null) { noCallSince = null; return Decision.UNREADABLE }
        if (callUp) { noCallSince = null; return Decision.WAIT }
        val since = noCallSince ?: nowMs.also { noCallSince = it }
        return if (nowMs - since >= quietMs) Decision.STOP else Decision.WAIT
    }

    companion object {
        /**
         * No call audio mode and no VOICE_COMMUNICATION playback for this long before the daemon stops the recording
         * itself. Longer than the app's own wait for a young VoIP call's audio mode to come back
         * (VoipRingDipPolicy.WAIT_FOR_RETURN_MS = 30 s; LINE runs in MODE_NORMAL), shorter than the cut-off rescue's 90 s.
         */
        const val QUIET_MS = 35_000L

        /** Whether a call is up: either signal says so; unreadable only when neither says so and one cannot be read. */
        fun callUp(modeIsCall: Boolean?, voiceCommActive: Boolean?): Boolean? = when {
            modeIsCall == true || voiceCommActive == true -> true
            modeIsCall == null || voiceCommActive == null -> null
            else -> false
        }

        /**
         * Any number of call signals: true if any says a call is up; null (unreadable) when none does and one cannot be
         * read, since an unreadable signal is never evidence of "no call"; false only when every one reads false.
         */
        fun callUpAny(vararg signals: Boolean?): Boolean? = when {
            signals.any { it == true } -> true
            signals.any { it == null } -> null
            else -> false
        }

        // AudioManager modes: RINGTONE, IN_CALL, IN_COMMUNICATION, CALL_SCREENING, CALL_REDIRECT, COMMUNICATION_REDIRECT.
        // Kept here (not read from the app's AfterCallPolicy) so the daemon loads nothing from the app's UI layer.
        fun isCallAudioMode(mode: Int): Boolean = mode in 1..6
    }
}

/**
 * Counts, per recording, how many separate calls the daemon saw while the app was gone, and whether any poll could not be
 * read. One episode read cleanly is the only thing that lets the restarted app call an orphaned app-call recording "saved in
 * full" (N16c): two episodes mean the file spans two calls, an unreadable poll means a second one may have gone unseen.
 */
/** Written by the orphan-watch thread, read by the binder thread (diagnosticDump): all access is synchronized. */
class CallEpisodes {
    @Volatile var episodes = 0
        private set
    @Volatile var unreadable = false
        private set
    private var up = false

    /** One poll of the combined call signal (null = unreadable). */
    @Synchronized fun onPoll(callUp: Boolean?) {
        when (callUp) {
            null -> unreadable = true
            true -> { if (!up) episodes++; up = true }
            false -> up = false
        }
    }

    /**
     * The first answered sign of the call arrived: episodes counted before it were the ring (the measured outgoing
     * Telegram dip, N16c / audit #5), not conversation. They are dropped and the count starts from the answer.
     * Returns how many were dropped. Once only; later calls change nothing.
     */
    @Synchronized fun markAnswered(): Int {
        if (answered) return 0
        answered = true
        val dropped = episodes
        episodes = 0
        up = false
        return dropped
    }

    @Volatile var answered = false
        private set

    /** A new recording session starts the count over. */
    @Synchronized fun reset() { episodes = 0; unreadable = false; up = false; answered = false }

    /** The dump the app queries: "call_episodes=<n> unreadable=<0|1>". */
    @Synchronized fun factLine(): SafeLine = SafeLine.of(RecorderLines.RS_EP_FACT, Arg.count(episodes), Arg.count(if (unreadable) 1 else 0))

    @Synchronized fun fact(): String = factLine().render()
}

/**
 * Samples the combined call signal while an APP-call recording runs into [CallEpisodes], independent of any app death, so
 * the Shizuku host (which has no orphan watch) reports the same count as the standalone daemon. Pure: [tick] does one poll.
 *
 * Every down read counts as a gap (no debounce): a false "saved in full" is worse than a false "cut off", and a tap on
 * Call again after a drop lands in a 1-4 s gap that a debounce would merge into one episode. Mid-call dips only read down
 * when EVERY signal is false (voice playback runs through mode dips; held/muted calls show the foreign recorder).
 * Episodes count from the first answered sign ([answerSign], the call-voice playback in the daemon): the measured
 * Telegram ring dip (6-10 s) before the answer is the ring, not a gap, so an outgoing Telegram orphan can read saved in
 * full (audit #5). Only a sign inside [PRE_ANSWER_WINDOW_MS] drops earlier episodes, and an app that never shows one is
 * counted exactly as before.
 */
class CallEpisodeSampler(
    private val read: () -> Boolean?,
    private val isRecording: () -> Boolean,
    private val isCurrent: () -> Boolean,
    private val episodes: CallEpisodes,
    private val unreadableNames: () -> List<String> = { emptyList() },
    private val now: () -> Long = { 0L },
    private val log: (SafeLine) -> Unit = {},
    private val detail: EpisodeDetail = EpisodeDetail(),
    private val answerSign: () -> Boolean = { false },
) {
    private val startedAt = now()
    private val unreadableLogged = mutableSetOf<String>()
    private var summaryLogged = false
    private var readFailureLogged = false

    /** One poll; false when the loop must end (recording over, or a newer session took over). */
    fun tick(): Boolean {
        if (!isCurrent() || !isRecording()) {
            if (!summaryLogged) {
                summaryLogged = true
                log(SafeLine.of(RecorderLines.RS_EP_END, Arg.line(episodes.factLine())))
            }
            return false
        }
        val value = try { read() } catch (t: Exception) {
            if (!readFailureLogged) { readFailureLogged = true; log(SafeLine.of(RecorderLines.RS_EP_READ_FAILED, Arg.cls(t))) }
            null
        }
        val offsetSec = (now() - startedAt) / 1000
        // The first answered sign inside the pre-answer window: what was counted before it was the ring. Past the
        // window, or with no sign ever, the plain count stands (the safe side: an app with no such sign reads as before).
        // An unreadable poll before the answer means the earlier episodes may hide a second call: they are kept (audit #5).
        if (!episodes.answered && !episodes.unreadable && now() - startedAt <= PRE_ANSWER_WINDOW_MS && runCatching(answerSign).getOrDefault(false)) {
            val dropped = episodes.markAnswered()
            detail.answered(offsetSec, dropped)
            log(SafeLine.of(RecorderLines.RS_EP_ANSWERED, Arg.seconds(offsetSec), Arg.count(dropped)))
        }
        val before = episodes.episodes
        episodes.onPoll(value)
        if (value == null) {
            unreadableNames().ifEmpty { listOf("call signals") }.forEach { detail.unreadable(it, offsetSec) }
            unreadableNames().filter { unreadableLogged.add(it) }.forEach { log(SafeLine.of(RecorderLines.RS_EP_CANNOT_READ, SignalWords.name(it))) }
        }
        if (episodes.episodes > before) {
            detail.episode(offsetSec)
            log(SafeLine.of(RecorderLines.RS_EP_BEGAN, Arg.count(episodes.episodes), Arg.seconds(offsetSec)))
        }
        return true
    }

    companion object {
        const val PRE_ANSWER_WINDOW_MS = 45_000L

        /** The audio-mode read, the playback read and the extra signals as one "call is up" value. */
        fun combine(mode: Boolean?, playback: Boolean?, extras: List<Boolean?>): Boolean? =
            OrphanSelfStop.callUpAny(mode, playback, *extras.toTypedArray())
    }
}

/** Starts the sampler thread without ever letting a failure to start leave the recording latch stuck. */
object EpisodeSamplerLauncher {
    fun launch(episodes: CallEpisodes, log: (SafeLine) -> Unit, detail: EpisodeDetail = EpisodeDetail(), starter: () -> Unit) {
        try {
            starter()
            detail.sampler(EpisodeDetail.SamplerState.OK)
        } catch (t: Throwable) {
            detail.sampler(EpisodeDetail.SamplerState.FAILED)
            episodes.onPoll(null) // unreadable: the verdict falls back to cut off
            log(SafeLine.of(RecorderLines.RS_EP_NOT_STARTED, Arg.cls(t)))
        }
    }
}

/**
 * A short, bounded account of one session's episode count, asked over the dump call ("call_episodes_detail") at verdict time.
 * The recorder process keeps no log file when debug logging is off, so this is what reaches the user's report. Thread-safe.
 */
class EpisodeDetail {
    enum class SamplerState(val text: String) { NOT_STARTED("not started"), OK("ok"), FAILED("failed") }

    private var state = SamplerState.NOT_STARTED
    private var unsupportedNames = emptyList<String>()
    private val episodeOffsets = mutableListOf<Long>()
    private val unreadableFirst = linkedMapOf<String, Long>()
    private var answeredAtSec: Long? = null
    private var droppedPreAnswer = 0

    @Synchronized fun sampler(state: SamplerState) { this.state = state }
    @Synchronized fun unsupported(names: List<String>) { unsupportedNames = names }
    @Synchronized fun answered(offsetSec: Long, dropped: Int) { answeredAtSec = offsetSec; droppedPreAnswer = dropped }
    @Synchronized fun episode(offsetSec: Long) { if (episodeOffsets.size < MAX_KEPT) episodeOffsets += offsetSec }
    @Synchronized fun episode(offsetSec: Int) = episode(offsetSec.toLong())
    @Synchronized fun unreadable(name: String, offsetSec: Long) { if (unreadableFirst.size < MAX_KEPT) unreadableFirst.putIfAbsent(name, offsetSec) }
    @Synchronized fun unreadable(name: String, offsetSec: Int) = unreadable(name, offsetSec.toLong())

    /** A new session starts empty (the sampler state returns to "not started" until an app-call session starts one). */
    @Synchronized fun reset() {
        state = SamplerState.NOT_STARTED; unsupportedNames = emptyList(); episodeOffsets.clear(); unreadableFirst.clear()
        answeredAtSec = null; droppedPreAnswer = 0
    }

    @Synchronized fun format(): String {
        val eps = episodeOffsets.take(SHOWN).joinToString(",") { "+${it}s" }.ifEmpty { "none" } +
            if (episodeOffsets.size > SHOWN) ",+${episodeOffsets.size - SHOWN} more" else ""
        val unreadable = unreadableFirst.entries.take(SHOWN).joinToString(",") { "${it.key}@+${it.value}s" }.ifEmpty { "none" }
        val unsupported = unsupportedNames.joinToString(",").ifEmpty { "none" }
        val answer = answeredAtSec?.let { "; answered at +${it}s (dropped $droppedPreAnswer)" }.orEmpty()
        return "episodes at $eps$answer; unreadable: $unreadable; unsupported: $unsupported; sampler=${state.text}".take(MAX_CHARS)
    }

    private companion object {
        const val MAX_KEPT = 50
        const val SHOWN = 6
        const val MAX_CHARS = 200
    }
}

/** The call signals' own names as closed words for the sampler's lines (BabApps #484 A2); anything else reads `<other>`. */
internal object SignalWords {
    fun name(text: String): Arg = Arg.line(
        SafeLine.of(
            when (text) {
                "audio mode" -> RecorderLines.RS_SIG_AUDIO_MODE
                "voice-communication playback" -> RecorderLines.RS_SIG_PLAYBACK
                "call signals" -> RecorderLines.RS_SIG_ALL
                "foreign voice-communication recorder" -> RecorderLines.RS_SIG_FOREIGN
                "Telecom in-call flag" -> RecorderLines.RS_SIG_TELECOM
                else -> RecorderLines.RS_SIG_OTHER
            },
        ),
    )
}
