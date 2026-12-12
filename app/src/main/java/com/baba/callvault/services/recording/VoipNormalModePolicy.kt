/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.media.AudioManager
import com.baba.callvault.data.voip.VoipCallApps
import com.baba.callvault.data.voip.VoipCallApps.Standing
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.templates.VoipLines

/**
 * A second start signal for app calls, for the few apps that never leave `MODE_NORMAL` (BabApps item 108).
 *
 * [VoipCallDetector] starts on `MODE_IN_COMMUNICATION`. LINE on a POCO F8 Ultra (HyperOS 3) runs its call
 * with the mode left NORMAL: the 15:29-15:30 log shows a call-voice player and a call-voice recording both
 * live for 15 s and nothing started. This is the decision for that case, kept apart from the mode logic
 * (which does not change for any other app) and free of Android so it can be tested.
 *
 * Narrow on purpose. A call-voice player together with a call-voice recording, with the mode NORMAL, also
 * happens in a browser meeting or a game's voice chat. Only a proven calling app ([VoipCallApps.standing]: it declares
 * Telecom, it is on [VoipCallApps.MEASURED_NORMAL_MODE_APPS], or the user marked it) may start a recording this way, and
 * the player and the recording must both belong to it. An app that only declares Telecom also needs a live Telecom call of
 * its own (G03-C, design §4.1 R3-3): a declaration says the app CAN place Telecom calls, not that a voice room is one.
 */
object VoipNormalModePolicy {

    /** How long both must be live, without a gap, before this starts a recording. */
    const val HOLD_MS = 2_000L

    /** How long both must be gone before the call is ended; the same as the mode path's debounce. */
    const val END_DEBOUNCE_MS = VoipRingDipPolicy.NORMAL_END_DEBOUNCE_MS

    enum class Verdict {
        START,
        /** Everything fits but the pair has not been live long enough yet. */
        NOT_YET,
        MODE_IS_NOT_NORMAL,
        CARRIER_CALL,
        CALL_ALREADY_ACTIVE,
        NO_VOICE_PLAYER,
        NO_VOICE_RECORDING,
        NOT_ON_ALLOW_LIST,

        /** A Telecom-declaring app held a voice pair, and Telecom was read and had no call of its own: a voice room, not a call. */
        NO_TELECOM_CALL,
    }

    /** What reading Telecom said, for a package admitted by its declaration alone (rule 1). */
    sealed interface TelecomReading {
        /** Not read: no package needed it. */
        object NotNeeded : TelecomReading

        /** Failed, timed out, busy, cut short, old recorder or an unknown format: the unknown leads to a start. */
        object Unread : TelecomReading

        /** Read, no live call. */
        object Empty : TelecomReading

        /** Read: these packages own a live Telecom call. */
        data class Live(val packages: Set<String>) : TelecomReading
    }

    /** The packages that own both the call-voice player and the call-voice recording. */
    fun pairOwners(vcPlayerPackages: Set<String>, vcRecorderPackages: Set<String>): Set<String> =
        vcPlayerPackages intersect vcRecorderPackages

    /** The pair's owners that are proven calling apps, by [standing]. */
    fun provenOwners(pair: Set<String>, standing: (String) -> Standing): Set<String> = pair.filter { standing(it) != Standing.NONE }.toSet()

    /** Whether the judge must read Telecom: a proven owner exists, and none of them is admitted without a Telecom call. */
    fun needsTelecomRead(pair: Set<String>, standing: (String) -> Standing): Boolean {
        val proven = provenOwners(pair, standing)
        return proven.isNotEmpty() && proven.none { standing(it) == Standing.UNGATED }
    }

    /**
     * @param vcPlayerPackages    packages that own an active USAGE_VOICE_COMMUNICATION player.
     * @param vcRecorderPackages  packages that own an active VOICE_COMMUNICATION recording.
     * @param carrierCallUp       a carrier (managed) call is up.
     * @param heldMs              how long the player and the recording have both been live.
     */
    fun decide(
        mode: Int,
        carrierCallUp: Boolean,
        callActive: Boolean,
        vcPlayerPackages: Set<String>,
        vcRecorderPackages: Set<String>,
        heldMs: Long,
        standing: (String) -> Standing,
        telecom: TelecomReading = TelecomReading.NotNeeded,
    ): Verdict = when {
        mode != AudioManager.MODE_NORMAL -> Verdict.MODE_IS_NOT_NORMAL
        carrierCallUp -> Verdict.CARRIER_CALL
        callActive -> Verdict.CALL_ALREADY_ACTIVE
        vcPlayerPackages.isEmpty() -> Verdict.NO_VOICE_PLAYER
        vcRecorderPackages.isEmpty() -> Verdict.NO_VOICE_RECORDING
        provenOwners(pairOwners(vcPlayerPackages, vcRecorderPackages), standing).isEmpty() -> Verdict.NOT_ON_ALLOW_LIST
        !hasTelecomCall(pairOwners(vcPlayerPackages, vcRecorderPackages), standing, telecom) -> Verdict.NO_TELECOM_CALL
        heldMs < HOLD_MS -> Verdict.NOT_YET
        else -> Verdict.START
    }

    /**
     * The detector's judge (G03-C): [decide] on what the owners lookup read. No [evidence] (the lookup failed or never ran) means no
     * owner is a proven calling app and no Telecom word, so a verdict never rests on evidence that was dropped on the way.
     */
    fun judge(
        mode: Int,
        carrierCallUp: Boolean,
        callActive: Boolean,
        vcPlayerPackages: Set<String>,
        vcRecorderPackages: Set<String>,
        heldMs: Long,
        evidence: VoipNormalModeEvidence?,
    ): Verdict = decide(
        mode, carrierCallUp, callActive, vcPlayerPackages, vcRecorderPackages, heldMs,
        standing = evidence?.standing ?: VoipNormalModeEvidence.NO_STANDING,
        telecom = evidence?.telecom ?: TelecomReading.NotNeeded,
    )

    /**
     * The Telecom gate of rule 1. Any owner admitted without it (LINE, a user mark) passes. Otherwise the reading decides:
     * a live call of one of these owners passes; Telecom unread (or not read at all) passes too, because the unknown leads to
     * a recording; a read with no call of theirs does not.
     */
    private fun hasTelecomCall(pair: Set<String>, standing: (String) -> Standing, telecom: TelecomReading): Boolean {
        val proven = provenOwners(pair, standing)
        if (proven.any { standing(it) == Standing.UNGATED }) return true
        return when (telecom) {
            TelecomReading.NotNeeded, TelecomReading.Unread -> true
            TelecomReading.Empty -> false
            is TelecomReading.Live -> proven.any { it in telecom.packages }
        }
    }

    // ---- review C9: the judge is retried, never dropped ----

    /** Why a judge produced no verdict. */
    enum class JudgeFailure {
        /** Another owner lookup was still running (one at a time). */
        LOOKUP_BUSY,

        /** The recorder host was not connected. */
        HOST_NOT_CONNECTED,

        /** The host gave no answer (it died, or the dump failed or timed out). */
        NO_ANSWER,
    }

    enum class JudgeNext {
        /** The call starts. */
        STARTED,

        /** A successful look said no: not judged again for this candidate. */
        FINAL,

        /** Judge again as soon as the running lookup finishes. */
        RETRY_AFTER_LOOKUP,

        /** Judge again after [JUDGE_RETRY_MS]. */
        RETRY_LATER,

        /**
         * The fast tries are spent: judge again after [JUDGE_SLOW_RETRY_MS], for as long as the candidate lives
         * (review C9 rework). Never a permanent give-up: a recorder host can reconnect many seconds into the call
         * (the app restarted mid-call, Q25), and the call is still worth recording from then on.
         */
        RETRY_SLOW,
    }

    /** The wait before a judge is retried after no answer or a racy answer, for the first tries. */
    const val JUDGE_RETRY_MS = 1_500L

    /** Fast judges per candidate, the first included; slower after that, each being a `dumpsys audio` run. */
    const val MAX_FAST_JUDGE_TRIES = 5

    /**
     * The wait between judges once the fast tries are spent, and the first wait of the slow pacer ([SlowPacer]). It is the flat wait of a
     * live-read answer, a missing host, a busy lookup and a binder throw; only a dump-sourced judge whose answer did not change waits longer.
     */
    const val JUDGE_SLOW_RETRY_MS = 10_000L

    /** The longest wait between two dump-sourced slow judges whose answer did not change. */
    const val JUDGE_SLOW_MAX_MS = 300_000L

    /** How many times a changed dump answer may take the gap back to [JUDGE_SLOW_RETRY_MS] in one candidate; after that the gap only grows. */
    const val MAX_GAP_RESETS = 8

    /** Why a waiting judge is run early. [HOST_BACK] outranks [NEW_AUDIO]. */
    enum class PullReason { NEW_AUDIO, HOST_BACK }

    /** What the lookup behind a judge was, for the slow pacer. */
    enum class LookupKind {
        /** No lookup ran (host not connected, another lookup running). */
        NONE,

        /** The recorder's live lists answered: no dump ran. */
        LIVE,

        /** `dumpsys audio` ran and answered. */
        DUMP,

        /** No answer: the binder threw (the host is dying), or the dump failed, timed out or came back empty. Flat wait, nothing learned. */
        NO_ANSWER,
    }

    /**
     * The slow phase's pacing for one candidate (BabApps #579). Immutable: every step returns a new value. Only a dump-sourced judge whose
     * answer did not change backs off ([gapMs]); a live answer, a missing host, a busy lookup and a binder throw wait the flat
     * [JUDGE_SLOW_RETRY_MS] and leave the gap alone.
     */
    data class SlowPacer(
        val gapMs: Long = JUDGE_SLOW_RETRY_MS,
        val lastDumpAnswer: String? = null,
        val gapResets: Int = 0,
        /** When the last dump-sourced lookup finished (elapsedRealtime), null = none yet. */
        val lastDumpAtMs: Long? = null,
        /** When the last slow judge finished, whatever its source, null = none yet. */
        val lastJudgeAtMs: Long? = null,
        /** A pull that arrived while a lookup was running: the judge after it runs early, once. */
        val pendingPull: PullReason? = null,
        val pullCounts: Map<PullReason, Int> = emptyMap(),
        /** The answer key of the last live or dump judge, null = none yet. A lookup that gave no answer leaves it alone. */
        val lastAnswer: String? = null,
        /** The last judge's answer equalled the one before it: a callback is no news until the answer changes (BabApps #579 round 2). */
        val settled: Boolean = false,
    )

    /**
     * The pacer after a slow judge, the wait before the next one, the pull that shortened that wait (if one did) and whether its line is
     * written. [waitedMs] is how long the judge had been waiting before this one.
     */
    data class Paced(val pacer: SlowPacer, val delayMs: Long, val pulled: PullReason? = null, val logPull: Boolean = false, val waitedMs: Long = 0L)

    /**
     * What waits after a slow judge ([JudgeNext.RETRY_SLOW]). [answerKey] identifies a dump answer (failure, verdict, who owns what), so
     * an unchanged one is told from a changed one; it is ignored for any other [kind].
     */
    fun afterSlowJudge(pacer: SlowPacer, kind: LookupKind, answerKey: String?, nowMs: Long): Paced {
        val waited = nowMs - (pacer.lastJudgeAtMs ?: nowMs)
        var next = pacer.copy(lastJudgeAtMs = nowMs)
        var delay = JUDGE_SLOW_RETRY_MS
        if (kind == LookupKind.LIVE || kind == LookupKind.DUMP) {
            val key = answerKey.orEmpty()
            next = next.copy(settled = pacer.lastAnswer == key, lastAnswer = key)
        }
        if (kind == LookupKind.DUMP) {
            val key = answerKey.orEmpty()
            val grown = minOf(pacer.gapMs * 2, JUDGE_SLOW_MAX_MS)
            val (gap, resets) = when {
                pacer.lastDumpAnswer == null -> JUDGE_SLOW_RETRY_MS to pacer.gapResets
                pacer.lastDumpAnswer == key -> grown to pacer.gapResets
                pacer.gapResets < MAX_GAP_RESETS -> JUDGE_SLOW_RETRY_MS to pacer.gapResets + 1
                else -> grown to pacer.gapResets
            }
            next = next.copy(gapMs = gap, gapResets = resets, lastDumpAnswer = key, lastDumpAtMs = nowMs)
            delay = gap
        }
        val pending = pacer.pendingPull ?: return Paced(next, delay, waitedMs = waited)
        val counted = countPull(next.copy(pendingPull = null), pending)
        return Paced(counted.first, minOf(delay, pullDelayMs(counted.first, pending, nowMs)), pending, counted.second, waited)
    }

    /**
     * How long a pull of a waiting judge waits from [nowMs]. A host that is back is judged at once. New audio waits for the floors that
     * keep a callback storm cheap: 10 s after the last dump, and after any judge the fast retry while its answer is still moving, but
     * the flat [JUDGE_SLOW_RETRY_MS] once two judges in a row gave the same answer ([SlowPacer.settled]), until the answer changes. So a
     * storm of callbacks costs at most one judge per 10 s plus the one or two that saw the answer change, the rate of the flat wait.
     */
    fun pullDelayMs(pacer: SlowPacer, reason: PullReason, nowMs: Long): Long = when (reason) {
        PullReason.HOST_BACK -> 0L
        PullReason.NEW_AUDIO -> maxOf(
            0L,
            pacer.lastDumpAtMs?.let { it + JUDGE_SLOW_RETRY_MS - nowMs } ?: 0L,
            pacer.lastJudgeAtMs?.let { it + (if (pacer.settled) JUDGE_SLOW_RETRY_MS else JUDGE_RETRY_MS) - nowMs } ?: 0L,
        )
    }

    /** A pull that arrives while a lookup runs is kept for the judge that follows it; the stronger reason is kept. */
    fun withPendingPull(pacer: SlowPacer, reason: PullReason): SlowPacer =
        if (pacer.pendingPull == PullReason.HOST_BACK) pacer else pacer.copy(pendingPull = reason)

    /** A pull happened: the pacer with it counted, and whether this one is written to the always-on log (the 1st, 2nd, 4th, 8th ... of its reason). */
    fun afterPull(pacer: SlowPacer, reason: PullReason): Pair<SlowPacer, Boolean> = countPull(pacer, reason)

    private fun countPull(pacer: SlowPacer, reason: PullReason): Pair<SlowPacer, Boolean> {
        val n = (pacer.pullCounts[reason] ?: 0) + 1
        return pacer.copy(pullCounts = pacer.pullCounts + (reason to n)) to (n and (n - 1) == 0)
    }

    /** Unchanged checks before the first repeat line (a minute at the slow pace); the gap then doubles each time. */
    const val SLOW_CHECKS_PER_LOG_LINE = 6

    /**
     * Whether the slow check after [triesUsed] judges gets an always-on line: the first one, then after
     * [SLOW_CHECKS_PER_LOG_LINE] more, then at ever doubling gaps. The always-on journal is 128 KB and must keep the
     * call outcome lines, so a host that stays away for hours costs a handful of lines, not one a minute.
     */
    fun logSlowCheck(triesUsed: Int): Boolean {
        if (triesUsed < MAX_FAST_JUDGE_TRIES) return false
        return isLogPoint(triesUsed - MAX_FAST_JUDGE_TRIES)
    }

    /** 0, then [SLOW_CHECKS_PER_LOG_LINE] times a power of two. */
    private fun isLogPoint(n: Int): Boolean {
        if (n == 0) return true
        if (n % SLOW_CHECKS_PER_LOG_LINE != 0) return false
        val k = n / SLOW_CHECKS_PER_LOG_LINE
        return k and (k - 1) == 0
    }

    /** What to do when the check could not read the audio state (merge-gate item 2). */
    data class ReadFailure(val rearm: Boolean, val log: Boolean)

    /**
     * A check that could not read the audio state (AudioManager threw) is re-armed while its candidate lives, so a
     * transient failure cannot end the checks for good; it is logged once per candidate.
     */
    fun onConfirmReadFailed(candidateLive: Boolean, alreadyLogged: Boolean): ReadFailure =
        ReadFailure(rearm = candidateLive, log = candidateLive && !alreadyLogged)

    /**
     * Lets a judge's owners line into the always-on journal only when it differs from the last one written, plus a
     * "still checking" line at ever doubling gaps while it stays the same (merge-gate item 1). One per candidate.
     */
    class JudgeLogGate {
        private var last: String? = null
        private var unchanged = 0

        /** The line to write for [line], or null to write nothing. */
        fun admit(line: String): String? {
            if (line != last) {
                val skipped = unchanged
                last = line
                unchanged = 0
                return if (skipped > 0) "$line (after $skipped unchanged checks)" else line
            }
            unchanged++
            return if (isLogPoint(unchanged)) "still checking: $line (unchanged for $unchanged checks)" else null
        }

        /** [admit] for a typed line: the same gate (equal when rendered equal), the extra words as templates. */
        fun admit(line: SafeLine): SafeLine? {
            val text = line.render()
            if (text != last) {
                val skipped = unchanged
                last = text
                unchanged = 0
                return if (skipped > 0) SafeLine.of(VoipLines.OWNERS_AFTER_UNCHANGED, Arg.line(line), Arg.count(skipped)) else line
            }
            unchanged++
            return if (isLogPoint(unchanged)) SafeLine.of(VoipLines.OWNERS_STILL_CHECKING, Arg.line(line), Arg.count(unchanged)) else null
        }
    }

    /**
     * What follows a judge of a normal-mode candidate (review C9). The judge used to be one-shot: a lookup already
     * running, a missing recorder host or a failed dump left the candidate judged for the rest of the call, so a
     * LINE call that stayed live was neither recorded nor reported. Only a verdict from a successful dump that
     * rules the call out is final; a dump that misses audio the app itself still sees ([appSeesPair]) is racy and
     * retried. [triesUsed] counts the judges of this candidate so far, this one included.
     */
    fun afterJudge(failure: JudgeFailure?, verdict: Verdict?, appSeesPair: Boolean, triesUsed: Int): JudgeNext {
        if (failure == null) {
            when (verdict) {
                Verdict.START -> return JudgeNext.STARTED
                Verdict.NOT_ON_ALLOW_LIST, Verdict.CARRIER_CALL, Verdict.CALL_ALREADY_ACTIVE, Verdict.MODE_IS_NOT_NORMAL ->
                    return JudgeNext.FINAL
                // Telecom follows the audio by a moment, so a missing call is judged again for the fast tries only. A voice
                // room of a Telecom-declaring app must not cost a `dumpsys audio` every 10 s for as long as it lives.
                Verdict.NO_TELECOM_CALL ->
                    return if (triesUsed >= MAX_FAST_JUDGE_TRIES) JudgeNext.FINAL else JudgeNext.RETRY_LATER
                Verdict.NO_VOICE_PLAYER, Verdict.NO_VOICE_RECORDING, Verdict.NOT_YET, null ->
                    if (!appSeesPair) return JudgeNext.FINAL
            }
        }
        if (triesUsed >= MAX_FAST_JUDGE_TRIES) return JudgeNext.RETRY_SLOW
        return if (failure == JudgeFailure.LOOKUP_BUSY) JudgeNext.RETRY_AFTER_LOOKUP else JudgeNext.RETRY_LATER
    }

    /**
     * Whether a call started by this path is over: the mode is still NORMAL and neither a call-voice
     * player nor a call-voice recording is live. (A mode other than NORMAL hands the call to the
     * mode-driven logic, which ends it by its own rules.)
     */
    fun shouldEnd(mode: Int, vcPlayers: Int, vcRecorders: Int): Boolean =
        mode == AudioManager.MODE_NORMAL && vcPlayers == 0 && vcRecorders == 0

    /**
     * A call this path started that moved into call mode and is now back in NORMAL with its call-voice player and
     * recording still live goes back to the pair watch ([shouldEnd]) instead of being ended by the mode (review
     * C14). Ending it by the mode published the recording 1.5 s later while LINE's call went on, and the pair watch
     * then opened a second file a few seconds after. A call the mode started is never handed back: its own rules
     * (the dip debounce, Q32) stay as they are.
     */
    fun handBackToPairWatch(startedNormal: Boolean, mode: Int, vcPlayers: Int, vcRecorders: Int): Boolean =
        startedNormal && mode == AudioManager.MODE_NORMAL && vcPlayers > 0 && vcRecorders > 0

    // ---- reading `dumpsys audio` (run by the recorder host: the app is shown anonymised configurations) ----

    data class Player(val uid: Int, val usage: String, val contentType: String)
    data class Recorder(val uid: Int, val packageName: String?, val source: String)
    data class Owners(val players: List<Player>, val recorders: List<Recorder>)

    private val PLAYER_UID = Regex("""u/pid:(\d+)/\d+""")
    private val USAGE = Regex("""usage=(\w+)""")
    private val CONTENT = Regex("""content=(\w+)""")
    private val REC_SOURCE = Regex("""source client=(\w+)""")
    private val REC_UID = Regex("""-- uid:(\d+)""")
    private val REC_PACK = Regex("""-- pack:(\S+)""")

    private const val USAGE_VC = "USAGE_VOICE_COMMUNICATION"
    private const val SOURCE_VC = "VOICE_COMMUNICATION"

    /**
     * Reads the `voip_owners` dump: the started players and the live recordings, one per line. Players
     * that are not started (idle, paused, stopped) are left out, so only live audio counts.
     */
    fun parseOwners(dump: String): Owners {
        val players = ArrayList<Player>()
        val recorders = ArrayList<Recorder>()
        // The audio service prints "riid N; active? true|false" and then the recording's own line, and it
        // lists recordings that were opened but never started too. null = no such line seen.
        var recordingActive: Boolean? = null
        for (line in dump.lineSequence()) {
            if (line.contains("; active? ")) {
                recordingActive = line.contains("active? true")
                continue
            }
            if (line.contains("AudioPlaybackConfiguration")) {
                if (!line.contains("state:started")) continue
                val uid = PLAYER_UID.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val usage = USAGE.find(line)?.groupValues?.get(1) ?: "?"
                val content = CONTENT.find(line)?.groupValues?.get(1) ?: "?"
                players += Player(uid, usage, content)
            } else if (line.contains("source client=")) {
                val active = recordingActive
                recordingActive = null
                if (active == false) continue
                val uid = REC_UID.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val source = REC_SOURCE.find(line)?.groupValues?.get(1) ?: "?"
                val pack = REC_PACK.find(line)?.groupValues?.get(1)?.takeIf { it != "null" }
                recorders += Recorder(uid, pack, source)
            }
        }
        return Owners(players, recorders)
    }

    /** Packages that own a started call-voice player, [packagesFor] mapping each uid to its packages. */
    fun voicePlayerPackages(owners: Owners, packagesFor: (Int) -> List<String>): Set<String> =
        owners.players.filter { it.usage == USAGE_VC }.flatMap { packagesFor(it.uid) }.toSet()

    /** Packages that own a live call-voice recording; the dump's own package name counts as well. */
    fun voiceRecorderPackages(owners: Owners, packagesFor: (Int) -> List<String>): Set<String> =
        owners.recorders.filter { it.source == SOURCE_VC }
            .flatMap { r -> listOfNotNull(r.packageName) + packagesFor(r.uid) }.toSet()

    /**
     * [voiceRecorderPackages], or — when the dump listed no recording line at all although the app itself
     * sees a call-voice recording (a ROM that words the line differently) — the player's own packages.
     * Never used when the dump did list recordings: those are read as they are.
     */
    fun recorderPackagesOrPlayers(
        owners: Owners,
        packagesFor: (Int) -> List<String>,
        appSeesVoiceRecording: Boolean,
        playerPackages: Set<String>,
    ): Set<String> {
        val read = voiceRecorderPackages(owners, packagesFor)
        return if (read.isEmpty() && owners.recorders.isEmpty() && appSeesVoiceRecording) playerPackages else read
    }

    /**
     * [describe] as a typed line. The players' usage/content type and the recordings' source come from the host's dump (framework
     * constants), so they are read through the closed tables of [RecorderTextNames] (`UNRECOGNISED` for a name not in them); the packages are [Arg.pkg] (a known calling app by name, any other one as a salted key).
     */
    fun ownersLine(owners: Owners, playerPackages: Set<String>, recorderPackages: Set<String>, standing: (String) -> Standing): SafeLine {
        val matched = provenOwners(pairOwners(playerPackages, recorderPackages), standing)
        fun pkgs(set: Set<String>) = Arg.list(set.sorted().map { Arg.pkg(it) }, ListSep.COMMA)
        val allow = if (matched.isEmpty()) SafeLine.of(VoipLines.OWNERS_NO_MATCH) else SafeLine.of(VoipLines.OWNERS_MATCH, pkgs(matched))
        return SafeLine.of(
            VoipLines.OWNERS_LINE,
            Arg.list(owners.players.map { Arg.line(SafeLine.of(VoipLines.RT_OWN_PLAYER, Arg.code(RecorderTextNames.usage(it.usage)), Arg.code(RecorderTextNames.content(it.contentType)))) }, ListSep.COMMA_TIGHT),
            pkgs(playerPackages),
            Arg.list(owners.recorders.map { Arg.code(RecorderTextNames.source(it.source)) }, ListSep.COMMA_TIGHT),
            pkgs(recorderPackages),
            Arg.line(allow),
        )
    }

    /** One line for the log: who owns what, and whether the allow-list matched. */
    fun describe(
        owners: Owners,
        playerPackages: Set<String>,
        recorderPackages: Set<String>,
        standing: (String) -> Standing,
    ): String {
        val matched = provenOwners(pairOwners(playerPackages, recorderPackages), standing)
        val players = owners.players.joinToString(",", "[", "]") { "${it.usage.removePrefix("USAGE_")}/${it.contentType.removePrefix("CONTENT_TYPE_")}" }
        val recorders = owners.recorders.joinToString(",", "[", "]") { it.source }
        return "players=$players owners=${playerPackages.sorted()} recordings=$recorders owners=${recorderPackages.sorted()} " +
            "allowList=${if (matched.isEmpty()) "no match" else "MATCH ${matched.sorted()}"}"
    }
}
