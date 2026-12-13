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

    /** How many times a changed answer may take the gap back to [JUDGE_SLOW_RETRY_MS] in one candidate (counted per candidate); after that the gap only grows. */
    const val MAX_GAP_RESETS = 8

    /** Why a waiting judge is run early. */
    enum class PullReason { SIGNAL, HOST_BACK }

    /** What the lookup behind a judge was, for the slow pacer: each kind has its own gap. */
    enum class LookupKind {
        /** No lookup ran (host not connected). */
        NONE,

        /** The recorder's live lists answered: no dump ran. */
        LIVE,

        /** `dumpsys audio` ran and answered. */
        DUMP,

        /** The dump ran and gave nothing: the host's own 21 s cap, the app's 25 s bound, or a host still busy with an earlier dump. */
        DUMP_NO_ANSWER,

        /** The binder threw (the host is dying): no dump ran. */
        BINDER_THREW,
    }

    /**
     * The slow phase's pacing (BabApps #579 round 3). Immutable: every step returns a new value. One gap per [LookupKind]; each doubles
     * 10, 20, 40 ... 300 s while the judge of that kind learns nothing new, and a changed owners answer (live or dump) takes that kind back to
     * 10 s, [MAX_GAP_RESETS] times per CANDIDATE (round 4, I5: the count is the candidate's, the caller keeps it). A pull never shortens a gap:
     * it only runs a judge, and the next wait is the gap after it.
     */
    data class SlowPacer(
        /** The wait the last judge of each kind was given; a kind with no entry has not judged yet. */
        val gaps: Map<LookupKind, Long> = emptyMap(),
        /** The answer key of the last answered judge of a kind (live, dump). */
        val lastKeys: Map<LookupKind, String> = emptyMap(),
    )

    /** The pacer after a slow judge, the wait before the next one, and whether a gap reset was used. */
    data class Paced(val pacer: SlowPacer, val delayMs: Long, val usedReset: Boolean = false)

    /**
     * What waits after a slow judge ([JudgeNext.RETRY_SLOW]). [answerKey] identifies an answered judge's answer (failure, verdict, who owns
     * what), so an unchanged one is told from a changed one; it is ignored for a kind that gave no answer. [resetsUsed]: the gap resets this
     * candidate has used.
     */
    fun afterSlowJudge(pacer: SlowPacer, kind: LookupKind, answerKey: String?, resetsUsed: Int = 0): Paced {
        val answered = kind == LookupKind.LIVE || kind == LookupKind.DUMP
        val key = answerKey.orEmpty()
        val previous = pacer.gaps[kind]
        val grown = minOf((previous ?: JUDGE_SLOW_RETRY_MS) * 2, JUDGE_SLOW_MAX_MS)
        var reset = false
        val delay = when {
            previous == null -> JUDGE_SLOW_RETRY_MS
            answered && pacer.lastKeys[kind] != key && resetsUsed < MAX_GAP_RESETS -> { reset = true; JUDGE_SLOW_RETRY_MS }
            else -> grown
        }
        val keys = if (answered) pacer.lastKeys + (kind to key) else pacer.lastKeys
        return Paced(SlowPacer(pacer.gaps + (kind to delay), keys), delay, reset)
    }

    /**
     * A dump ran outside the slow phase (a first judge, its retry, a pulled judge): its kind's gap grows on the slow curve all the same
     * (BabApps #579 round 4, C2: 10 s, then doubling to [JUDGE_SLOW_MAX_MS]), so dumps pulled by new call audio cannot hold the floor at 10 s.
     */
    fun growDumpGap(pacer: SlowPacer, kind: LookupKind): SlowPacer {
        val previous = pacer.gaps[kind]
        val gap = if (previous == null) JUDGE_SLOW_RETRY_MS else minOf(previous * 2, JUDGE_SLOW_MAX_MS)
        return pacer.copy(gaps = pacer.gaps + (kind to gap))
    }

    /**
     * A fresh recorder binder: what was learnt about the old host's presence (no host, a binder that threw) is forgotten. The dump gaps are
     * kept (round 4, I7 / D3): they set the dump floor, and a host that respawns in a loop must not reset it to 10 s each time.
     */
    fun forgetHostGaps(pacer: SlowPacer): SlowPacer =
        pacer.copy(gaps = pacer.gaps - LookupKind.NONE - LookupKind.BINDER_THREW)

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
     * What follows a judge of a normal-mode candidate (review C9, BabApps #579 round 4). Only a verdict that rules the call out is final;
     * a missing side the app itself still sees ([appSeesPair]) is racy and retried.
     * - A busy lookup is judged again the moment it ends, in every phase (I4a). A missing host waits on the slow timer (its NONE gap) and
     *   for the host to come back; neither is a try.
     * - A read that gave no answer gets ONE retry of its audio ([retryAvailable], I4b); after that the slow timer, never a give-up (C9).
     * - NO_TELECOM_CALL and NOT_YET get the candidate's own fast retries ([candidateTries] below [MAX_FAST_JUDGE_TRIES]), then the slow timer:
     *   never final (I5 / D2), since Telecom follows the audio by a moment and the Telecom gate keeps a voice room cheap.
     * [triesUsed] is the process-wide count of judges: it decides how fast a racy missing side is judged again.
     */
    fun afterJudge(
        failure: JudgeFailure?,
        verdict: Verdict?,
        appSeesPair: Boolean,
        triesUsed: Int,
        candidateTries: Int = triesUsed,
        retryAvailable: Boolean = false,
    ): JudgeNext {
        when (failure) {
            JudgeFailure.LOOKUP_BUSY -> return JudgeNext.RETRY_AFTER_LOOKUP
            JudgeFailure.HOST_NOT_CONNECTED -> return JudgeNext.RETRY_SLOW
            JudgeFailure.NO_ANSWER -> return if (retryAvailable) JudgeNext.RETRY_LATER else JudgeNext.RETRY_SLOW
            null -> Unit
        }
        return when (verdict) {
            Verdict.START -> JudgeNext.STARTED
            Verdict.NOT_ON_ALLOW_LIST, Verdict.CARRIER_CALL, Verdict.CALL_ALREADY_ACTIVE, Verdict.MODE_IS_NOT_NORMAL -> JudgeNext.FINAL
            Verdict.NO_TELECOM_CALL, Verdict.NOT_YET ->
                if (candidateTries < MAX_FAST_JUDGE_TRIES) JudgeNext.RETRY_LATER else JudgeNext.RETRY_SLOW
            Verdict.NO_VOICE_PLAYER, Verdict.NO_VOICE_RECORDING, null -> when {
                !appSeesPair -> JudgeNext.FINAL
                triesUsed >= MAX_FAST_JUDGE_TRIES -> JudgeNext.RETRY_SLOW
                else -> JudgeNext.RETRY_LATER
            }
        }
    }

    /** The verdicts that depend on the audio alone (who plays, who records, who is allowed): the only ones the judge memo keeps (I5). */
    val AUDIO_ONLY_VERDICTS: Set<Verdict> = setOf(Verdict.NO_VOICE_PLAYER, Verdict.NO_VOICE_RECORDING, Verdict.NOT_ON_ALLOW_LIST)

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
