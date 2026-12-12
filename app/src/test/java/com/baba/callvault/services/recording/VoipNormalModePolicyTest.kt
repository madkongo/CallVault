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
import com.baba.callvault.services.recording.VoipNormalModePolicy.LookupKind
import com.baba.callvault.services.recording.VoipNormalModePolicy.PullReason
import com.baba.callvault.services.recording.VoipNormalModePolicy.SlowPacer
import com.baba.callvault.services.recording.VoipNormalModePolicy.TelecomReading
import com.baba.callvault.services.recording.VoipNormalModePolicy.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps item 108: LINE keeps the audio mode NORMAL, so its call is started from the audio itself. */
class VoipNormalModePolicyTest {

    private val normal = AudioManager.MODE_NORMAL
    private val line = "jp.naver.line.android"
    private val held = VoipNormalModePolicy.HOLD_MS

    private fun decide(
        mode: Int = normal,
        carrier: Boolean = false,
        active: Boolean = false,
        players: Set<String> = setOf(line),
        recorders: Set<String> = setOf(line),
        heldMs: Long = held,
        standing: (String) -> Standing = lineOnly,
        telecom: TelecomReading = TelecomReading.NotNeeded,
    ) = VoipNormalModePolicy.decide(mode, carrier, active, players, recorders, heldMs, standing, telecom)

    private val lineOnly: (String) -> Standing = { if (it == line) Standing.UNGATED else Standing.NONE }
    private val meet = "com.google.android.apps.tachyon"
    private val declared: (String) -> Standing = { if (it == meet) Standing.TELECOM_ONLY else Standing.NONE }

    @Test
    fun `LINE with a call-voice player and a call-voice recording starts`() {
        assertEquals(Verdict.START, decide())
    }

    @Test
    fun `another app in normal mode does not start`() {
        assertEquals(
            Verdict.NOT_ON_ALLOW_LIST,
            decide(players = setOf("us.zoom.videomeetings"), recorders = setOf("us.zoom.videomeetings")),
        )
    }

    @Test
    fun `a player from LINE and a recording from another app does not start`() {
        assertEquals(Verdict.NOT_ON_ALLOW_LIST, decide(recorders = setOf("com.example.dictation")))
    }

    @Test
    fun `a call-voice player alone does not start`() {
        assertEquals(Verdict.NO_VOICE_RECORDING, decide(recorders = emptySet()))
    }

    @Test
    fun `a call-voice recording alone does not start`() {
        assertEquals(Verdict.NO_VOICE_PLAYER, decide(players = emptySet()))
    }

    @Test
    fun `a carrier call does not start`() {
        assertEquals(Verdict.CARRIER_CALL, decide(carrier = true))
    }

    @Test
    fun `the mode-driven start is left alone`() {
        assertEquals(Verdict.MODE_IS_NOT_NORMAL, decide(mode = AudioManager.MODE_IN_COMMUNICATION))
        assertEquals(Verdict.MODE_IS_NOT_NORMAL, decide(mode = AudioManager.MODE_IN_CALL))
    }

    @Test
    fun `a call already being recorded is not started twice`() {
        assertEquals(Verdict.CALL_ALREADY_ACTIVE, decide(active = true))
    }

    @Test
    fun `both must be live for the hold time`() {
        assertEquals(Verdict.NOT_YET, decide(heldMs = held - 1))
        assertEquals(Verdict.START, decide(heldMs = held))
    }

    @Test
    fun `the measured normal-mode apps are just LINE`() {
        assertEquals(setOf("jp.naver.line.android"), VoipCallApps.MEASURED_NORMAL_MODE_APPS)
    }

    // ---- G03-C: the proven calling apps (design W2-G03 §4.1), one row per case of the verdict table ----

    @Test
    fun `a fresh install with LINE starts LINE exactly as 2_5_1 did, whatever LINE declares and Telecom says`() {
        val standing = { pkg: String -> VoipCallApps.standing(pkg, declaresTelecom = false, userMarked = emptySet()) }
        assertEquals(Standing.UNGATED, standing(line))
        for (tel in listOf(TelecomReading.NotNeeded, TelecomReading.Unread, TelecomReading.Empty, TelecomReading.Live(setOf("com.other")))) {
            assertEquals(tel.toString(), Verdict.START, decide(standing = standing, telecom = tel))
        }
    }

    @Test
    fun `a Telecom-declaring app starts only with a live Telecom call of its own`() {
        val pair = setOf(meet)
        assertEquals(Verdict.START, decide(players = pair, recorders = pair, standing = declared, telecom = TelecomReading.Live(setOf(meet))))
        assertEquals(Verdict.NO_TELECOM_CALL, decide(players = pair, recorders = pair, standing = declared, telecom = TelecomReading.Empty))
        assertEquals(
            Verdict.NO_TELECOM_CALL,
            decide(players = pair, recorders = pair, standing = declared, telecom = TelecomReading.Live(setOf("com.android.phone"))),
        )
    }

    @Test
    fun `an unreadable Telecom leads to a recording, never a skip`() {
        val pair = setOf(meet)
        assertEquals(Verdict.START, decide(players = pair, recorders = pair, standing = declared, telecom = TelecomReading.Unread))
        assertEquals(Verdict.START, decide(players = pair, recorders = pair, standing = declared, telecom = TelecomReading.NotNeeded))
    }

    @Test
    fun `an app that is only seen or seeded is no proven calling app and gets nothing in normal mode`() {
        val seenOnly = { _: String -> VoipCallApps.standing("com.openai.chatgpt", declaresTelecom = false, userMarked = emptySet()) }
        assertEquals(Standing.NONE, seenOnly(""))
        assertEquals(
            Verdict.NOT_ON_ALLOW_LIST,
            decide(players = setOf("com.openai.chatgpt"), recorders = setOf("com.openai.chatgpt"), standing = seenOnly),
        )
        assertTrue(VoipCallApps.isProtected(Standing.NONE, "com.openai.chatgpt", seen = setOf("com.openai.chatgpt"), seeds = emptySet()))
    }

    @Test
    fun `a user mark is ungated and a package that declares nothing and is not marked is nothing`() {
        assertEquals(Standing.UNGATED, VoipCallApps.standing("com.hellotalk", declaresTelecom = false, userMarked = setOf("com.hellotalk")))
        assertEquals(Standing.NONE, VoipCallApps.standing("com.hellotalk", declaresTelecom = false, userMarked = emptySet()))
        assertEquals(Standing.TELECOM_ONLY, VoipCallApps.standing("com.hellotalk", declaresTelecom = true, userMarked = emptySet()))
    }

    @Test
    fun `a split pair is nothing to start whatever the standings are`() {
        assertEquals(Verdict.NOT_ON_ALLOW_LIST, decide(players = setOf(line), recorders = setOf(meet), standing = { Standing.UNGATED }))
    }

    @Test
    fun `Telecom is read only when a proven owner needs it`() {
        val pair = setOf(meet)
        assertTrue(VoipNormalModePolicy.needsTelecomRead(pair, declared))
        assertFalse(VoipNormalModePolicy.needsTelecomRead(setOf(line), lineOnly))
        assertFalse(VoipNormalModePolicy.needsTelecomRead(setOf(line, meet), { if (it == line) Standing.UNGATED else Standing.TELECOM_ONLY }))
        assertFalse(VoipNormalModePolicy.needsTelecomRead(setOf("com.x"), lineOnly))
        assertFalse(VoipNormalModePolicy.needsTelecomRead(emptySet(), declared))
    }

    @Test
    fun `a declared app with no Telecom call is judged again for the fast tries only, then final`() {
        val tries = VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_LATER, VoipNormalModePolicy.afterJudge(null, Verdict.NO_TELECOM_CALL, true, 1))
        assertEquals(VoipNormalModePolicy.JudgeNext.FINAL, VoipNormalModePolicy.afterJudge(null, Verdict.NO_TELECOM_CALL, true, tries))
    }

    @Test
    fun `the call ends only when both are gone and the mode is normal`() {
        assertTrue(VoipNormalModePolicy.shouldEnd(normal, vcPlayers = 0, vcRecorders = 0))
        assertFalse(VoipNormalModePolicy.shouldEnd(normal, vcPlayers = 1, vcRecorders = 0))
        assertFalse(VoipNormalModePolicy.shouldEnd(normal, vcPlayers = 0, vcRecorders = 1))
        assertFalse(VoipNormalModePolicy.shouldEnd(AudioManager.MODE_IN_COMMUNICATION, 0, 0))
    }

    // ---- the dump, as the recorder host prints it (lines taken from a POCO F8 Ultra report) ----

    private val dump = """
        AudioPlaybackConfiguration piid:38247 deviceIds:[] type:android.media.MediaPlayer u/pid:10470/6498 state:started attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0x800 tags= bundle=null sessionId:29993 mutedState:none
        AudioPlaybackConfiguration piid:1975 deviceIds:[3] type:android.media.MediaPlayer u/pid:10273/5369 state:stopped attr:AudioAttributes: usage=USAGE_NOTIFICATION content=CONTENT_TYPE_UNKNOWN flags=0x800 tags= bundle=null sessionId:2049 mutedState:none
        AudioPlaybackConfiguration piid:37959 deviceIds:[3] type:android.media.AudioTrack u/pid:10454/20694 state:paused attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0xA00 tags= bundle=null sessionId:29713 mutedState:none
        riid 7701; active? true
          session:30001 -- source client=VOICE_COMMUNICATION, dev=AudioFormat -- uid:10470 -- patch:5 -- pack:jp.naver.line.android -- format client=x -- silenced:false -- effects client=
        riid 7702; active? true
          session:30009 -- source client=MIC, dev=AudioFormat -- uid:2000 -- patch:6 -- pack:com.android.shell -- format client=x -- silenced:false -- effects client=
        riid 7703; active? false
          session:30011 -- source client=VOICE_COMMUNICATION, dev=AudioFormat -- uid:10999 -- patch:7 -- pack:com.example.idle -- format client=x -- silenced:false -- effects client=
    """.trimIndent()

    @Test
    fun `the dump gives the live players and recordings and skips the stopped and paused ones`() {
        val owners = VoipNormalModePolicy.parseOwners(dump)
        assertEquals(1, owners.players.size)
        assertEquals(10470, owners.players[0].uid)
        assertEquals("USAGE_VOICE_COMMUNICATION", owners.players[0].usage)
        assertEquals(2, owners.recorders.size)
        assertEquals("jp.naver.line.android", owners.recorders[0].packageName)
    }

    @Test
    fun `only call-voice audio counts, and the owners are resolved to packages`() {
        val owners = VoipNormalModePolicy.parseOwners(dump)
        val players = VoipNormalModePolicy.voicePlayerPackages(owners) { uid -> if (uid == 10470) listOf(line) else emptyList() }
        val recorders = VoipNormalModePolicy.voiceRecorderPackages(owners) { emptyList() }
        assertEquals(setOf(line), players)
        assertEquals(setOf(line), recorders) // the shell's MIC capture (ours) is not a call-voice recording
        assertEquals(Verdict.START, decide(players = players, recorders = recorders))
    }

    @Test
    fun `an unreadable recording section falls back to the player's app, a readable one never does`() {
        val playerOnly = VoipNormalModePolicy.parseOwners(
            "AudioPlaybackConfiguration piid:1 deviceIds:[] type:android.media.MediaPlayer u/pid:10470/6498 state:started attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH"
        )
        val players = setOf(line)
        assertEquals(setOf(line), VoipNormalModePolicy.recorderPackagesOrPlayers(playerOnly, { emptyList() }, true, players))
        assertTrue(VoipNormalModePolicy.recorderPackagesOrPlayers(playerOnly, { emptyList() }, false, players).isEmpty())
        // The dump listed a recording (someone else's): it is read as it is, no fallback.
        val other = VoipNormalModePolicy.parseOwners(dump.lines().filter { !it.contains("30001") }.joinToString("\n"))
        assertTrue(VoipNormalModePolicy.recorderPackagesOrPlayers(other, { emptyList() }, true, players).isEmpty())
    }

    @Test
    fun `a media player and a mic recording are not a call`() {
        val owners = VoipNormalModePolicy.parseOwners(
            """
            AudioPlaybackConfiguration piid:1 deviceIds:[3] type:android.media.AudioTrack u/pid:10486/19175 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0xA00
            session:5 -- source client=MIC, dev=x -- uid:10486 -- patch:1 -- pack:jp.naver.line.android -- format client=x
            """.trimIndent()
        )
        assertTrue(VoipNormalModePolicy.voicePlayerPackages(owners) { listOf(line) }.isEmpty())
        assertTrue(VoipNormalModePolicy.voiceRecorderPackages(owners) { listOf(line) }.isEmpty())
    }

    // ---- review C9: the one-shot judge must never drop a live LINE call silently ----

    private fun next(failure: VoipNormalModePolicy.JudgeFailure?, verdict: Verdict?, pair: Boolean = true, tries: Int = 1) =
        VoipNormalModePolicy.afterJudge(failure, verdict, appSeesPair = pair, triesUsed = tries)

    @Test
    fun `a judge that meets a lookup already running tries again when it finishes`() {
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_AFTER_LOOKUP, next(VoipNormalModePolicy.JudgeFailure.LOOKUP_BUSY, null))
    }

    @Test
    fun `no recorder host or no answer from it is tried again a little later`() {
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_LATER, next(VoipNormalModePolicy.JudgeFailure.HOST_NOT_CONNECTED, null))
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_LATER, next(VoipNormalModePolicy.JudgeFailure.NO_ANSWER, null))
    }

    @Test
    fun `a dump that misses audio the app still sees is racy and tried again`() {
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_LATER, next(null, Verdict.NO_VOICE_PLAYER, pair = true))
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_LATER, next(null, Verdict.NO_VOICE_RECORDING, pair = true))
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_LATER, next(null, Verdict.NOT_YET, pair = true))
        // The pair is gone: nothing to retry for.
        assertEquals(VoipNormalModePolicy.JudgeNext.FINAL, next(null, Verdict.NO_VOICE_PLAYER, pair = false))
    }

    @Test
    fun `a successful dump that rules the pair out is final, so a game's voice chat costs one dump`() {
        assertEquals(VoipNormalModePolicy.JudgeNext.FINAL, next(null, Verdict.NOT_ON_ALLOW_LIST))
        assertEquals(VoipNormalModePolicy.JudgeNext.FINAL, next(null, Verdict.CARRIER_CALL))
        assertEquals(VoipNormalModePolicy.JudgeNext.FINAL, next(null, Verdict.CALL_ALREADY_ACTIVE))
        assertEquals(VoipNormalModePolicy.JudgeNext.FINAL, next(null, Verdict.MODE_IS_NOT_NORMAL))
    }

    @Test
    fun `a start is a start`() {
        assertEquals(VoipNormalModePolicy.JudgeNext.STARTED, next(null, Verdict.START))
    }

    @Test
    fun `after the fast tries a live candidate keeps being checked slowly, never given up`() {
        // Review C9 rework: a recorder host that reconnects after ~10 s (the app restarted mid-call, Q25) must still
        // get the call recorded; a permanent give-up after 7.5 s lost it.
        val max = VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES
        assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_LATER, next(VoipNormalModePolicy.JudgeFailure.HOST_NOT_CONNECTED, null, tries = max - 1))
        for (tries in listOf(max, max + 1, 50, 10_000)) {
            assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_SLOW, next(VoipNormalModePolicy.JudgeFailure.HOST_NOT_CONNECTED, null, tries = tries))
            assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_SLOW, next(VoipNormalModePolicy.JudgeFailure.NO_ANSWER, null, tries = tries))
            assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_SLOW, next(VoipNormalModePolicy.JudgeFailure.LOOKUP_BUSY, null, tries = tries))
            assertEquals(VoipNormalModePolicy.JudgeNext.RETRY_SLOW, next(null, Verdict.NO_VOICE_PLAYER, pair = true, tries = tries))
        }
        assertTrue(VoipNormalModePolicy.JudgeNext.entries.none { it.name == "GIVE_UP" })
        assertTrue(VoipNormalModePolicy.JUDGE_SLOW_RETRY_MS > VoipNormalModePolicy.JUDGE_RETRY_MS)
        // A start on any try still starts; a successful "no" is still final.
        assertEquals(VoipNormalModePolicy.JudgeNext.STARTED, next(null, Verdict.START, tries = 10_000))
        assertEquals(VoipNormalModePolicy.JudgeNext.FINAL, next(null, Verdict.NOT_ON_ALLOW_LIST, tries = 10_000))
    }

    @Test
    fun `slow checks are logged now and then, not every time`() {
        val max = VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES
        assertTrue(VoipNormalModePolicy.logSlowCheck(max))
        assertTrue(!VoipNormalModePolicy.logSlowCheck(max + 1))
        assertTrue(VoipNormalModePolicy.logSlowCheck(max + VoipNormalModePolicy.SLOW_CHECKS_PER_LOG_LINE))
    }

    @Test
    fun `a thousand identical checks write a handful of always-on lines, not one each`() {
        // Merge-gate item 1: with the host down for a long LINE call (Q25) every 10 s check wrote a line into the
        // 128 KB always-on journal, pushing out the outcome lines that file exists to keep.
        val gate = VoipNormalModePolicy.JudgeLogGate()
        val written = (1..1_000).mapNotNull { gate.admit("owners unknown (the recorder host gave no answer)") }
        assertTrue("${written.size} lines", written.size <= 12)
        assertTrue(written.first().contains("owners unknown"))
        assertTrue(written.drop(1).all { it.startsWith("still checking") })
        // A changed answer is written at once.
        assertEquals("players=[VOICE] allowList=MATCH", gate.admit("players=[VOICE] allowList=MATCH")!!.substringBefore(" (after"))
        // And the slow-check summary line is just as bounded.
        val slow = (VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES..VoipNormalModePolicy.MAX_FAST_JUDGE_TRIES + 1_000)
            .count { VoipNormalModePolicy.logSlowCheck(it) }
        assertTrue("$slow slow lines", slow <= 12)
    }

    @Test
    fun `a failed audio read during a live candidate re-arms the check and is logged once`() {
        // Merge-gate item 2: a throwing snapshot read returned without re-arming, ending the checks for good.
        val first = VoipNormalModePolicy.onConfirmReadFailed(candidateLive = true, alreadyLogged = false)
        assertTrue(first.rearm); assertTrue(first.log)
        val again = VoipNormalModePolicy.onConfirmReadFailed(candidateLive = true, alreadyLogged = true)
        assertTrue(again.rearm); assertFalse(again.log)
        val gone = VoipNormalModePolicy.onConfirmReadFailed(candidateLive = false, alreadyLogged = false)
        assertFalse(gone.rearm)
    }

    // ---- review C14: a LINE call that visits call mode and comes back is not ended by the mode ----

    @Test
    fun `a normal-started call back in NORMAL with its pair still live goes back to the pair watch`() {
        // NORMAL -> IN_COMMUNICATION -> NORMAL with LINE's call-voice player and recording live: one file goes on.
        assertTrue(VoipNormalModePolicy.handBackToPairWatch(startedNormal = true, mode = AudioManager.MODE_NORMAL, vcPlayers = 1, vcRecorders = 1))
    }

    @Test
    fun `the mode ends it when the pair is gone, or when it never started from the pair`() {
        assertFalse(VoipNormalModePolicy.handBackToPairWatch(startedNormal = true, mode = AudioManager.MODE_NORMAL, vcPlayers = 0, vcRecorders = 0))
        assertFalse(VoipNormalModePolicy.handBackToPairWatch(startedNormal = true, mode = AudioManager.MODE_NORMAL, vcPlayers = 1, vcRecorders = 0))
        // A mode-started call (WhatsApp, Telegram): unchanged, the mode rules end it (Q32's debounce included).
        assertFalse(VoipNormalModePolicy.handBackToPairWatch(startedNormal = false, mode = AudioManager.MODE_NORMAL, vcPlayers = 1, vcRecorders = 1))
        // Not NORMAL (a carrier call took the mode): not handed back.
        assertFalse(VoipNormalModePolicy.handBackToPairWatch(startedNormal = true, mode = AudioManager.MODE_IN_CALL, vcPlayers = 1, vcRecorders = 1))
    }

    // ---- BabApps #579: the slow phase paces itself; a live-read answer and a binder throw never back off ----

    private val pacing = VoipNormalModePolicy
    private fun dumpJudges(answer: String, count: Int, start: SlowPacer = SlowPacer(), startAt: Long = 0L): List<Long> {
        var p = start
        var now = startAt
        val gaps = ArrayList<Long>()
        repeat(count) {
            val paced = pacing.afterSlowJudge(p, LookupKind.DUMP, answer, now)
            p = paced.pacer
            gaps += paced.delayMs
            now += paced.delayMs
        }
        return gaps
    }

    @Test
    fun `an unchanged dump answer waits 10, 20, 40, 80, 160 then 300 seconds, and stays at 300`() {
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 300_000L, 300_000L, 300_000L), dumpJudges("no_voice_recording", 8))
    }

    @Test
    fun `a changed dump answer takes the gap back to 10 seconds, but only eight times per candidate`() {
        var p = SlowPacer()
        var now = 0L
        val gaps = ArrayList<Long>()
        for (n in 1..14) {
            val paced = pacing.afterSlowJudge(p, LookupKind.DUMP, "answer-$n", now)   // every answer is new
            p = paced.pacer
            gaps += paced.delayMs
            now += paced.delayMs
        }
        // The first sight and eight resets keep 10 s; after that the gap only doubles, so a flapping dump cannot hold the flat rate.
        assertEquals(List(9) { 10_000L } + listOf(20_000L, 40_000L, 80_000L, 160_000L, 300_000L), gaps)
    }

    @Test
    fun `a live answer, no lookup and a binder throw wait a flat 10 seconds and never move the dump gap`() {
        var p = SlowPacer()
        for (kind in listOf(LookupKind.LIVE, LookupKind.NONE, LookupKind.NO_ANSWER)) {
            repeat(50) { n ->
                val paced = pacing.afterSlowJudge(p, kind, "same", 1_000L * n)
                assertEquals(kind.name, 10_000L, paced.delayMs)
                p = paced.pacer
            }
        }
        assertEquals("the gap is untouched", 10_000L, p.gapMs)
        assertEquals("a dump has not run", null, p.lastDumpAtMs)
        // After 150 flat judges the first dump answer still starts the ramp from 10 s.
        assertEquals(listOf(10_000L, 20_000L), dumpJudges("same", 2, p, startAt = 200_000L))
    }

    @Test
    fun `a binder throw between two dump judges does not move the gap`() {
        val first = pacing.afterSlowJudge(SlowPacer(), LookupKind.DUMP, "x", 0L)
        val threw = pacing.afterSlowJudge(first.pacer, LookupKind.NO_ANSWER, null, 10_000L)
        val second = pacing.afterSlowJudge(threw.pacer, LookupKind.DUMP, "x", 20_000L)
        assertEquals(listOf(10_000L, 10_000L, 20_000L), listOf(first.delayMs, threw.delayMs, second.delayMs))
    }

    @Test
    fun `new audio pulls a waiting judge to ten seconds after the last dump, never earlier, and never later than now`() {
        var p = SlowPacer()
        p = pacing.afterSlowJudge(p, LookupKind.DUMP, "x", 100_000L).pacer
        assertEquals("3 s after a dump the pull waits for the 10 s floor", 7_000L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 103_000L))
        assertEquals("long after a dump it is now", 0L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 400_000L))
    }

    @Test
    fun `new audio after a live judge is pulled to now but not faster than the fast retry`() {
        val p = pacing.afterSlowJudge(SlowPacer(), LookupKind.LIVE, null, 100_000L).pacer
        assertEquals(VoipNormalModePolicy.JUDGE_RETRY_MS - 200L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 100_200L))
        assertEquals(0L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 105_000L))
    }

    @Test
    fun `a host that is back is judged at once, whatever the last dump was`() {
        val p = pacing.afterSlowJudge(SlowPacer(), LookupKind.DUMP, "x", 100_000L).pacer
        assertEquals(0L, pacing.pullDelayMs(p, PullReason.HOST_BACK, 100_001L))
    }

    @Test
    fun `a pull that arrived during a lookup shortens the wait after it, once, and the stronger reason wins`() {
        // A deep back-off: the 5th unchanged dump answer would wait 160 s.
        var p = SlowPacer()
        var now = 0L
        repeat(4) { val paced = pacing.afterSlowJudge(p, LookupKind.DUMP, "x", now); p = paced.pacer; now += paced.delayMs }
        val audio = pacing.withPendingPull(p, PullReason.NEW_AUDIO)
        val afterAudio = pacing.afterSlowJudge(audio, LookupKind.DUMP, "x", now)
        assertEquals("the lookup that just ended was a dump: the 10 s floor", 10_000L, afterAudio.delayMs)
        assertEquals(PullReason.NEW_AUDIO, afterAudio.pulled)
        assertEquals("the flag is spent", null, afterAudio.pacer.pendingPull)
        assertEquals("the gap still doubled behind it", 160_000L, afterAudio.pacer.gapMs)
        val both = pacing.withPendingPull(pacing.withPendingPull(p, PullReason.HOST_BACK), PullReason.NEW_AUDIO)
        assertEquals(PullReason.HOST_BACK, both.pendingPull)
        val back = pacing.afterSlowJudge(both, LookupKind.NO_ANSWER, null, now)
        assertEquals(0L, back.delayMs)
        assertEquals(PullReason.HOST_BACK, back.pulled)
        val next = pacing.afterSlowJudge(back.pacer, LookupKind.LIVE, null, now + 1L)
        assertEquals("only one judge is pulled by one pending flag", 10_000L, next.delayMs)
    }

    @Test
    fun `pull lines are logged at the first, second, fourth, eighth pull of a reason, not every time`() {
        var p = SlowPacer()
        val logged = ArrayList<Int>()
        for (n in 1..20) {
            val (next, log) = pacing.afterPull(p, PullReason.NEW_AUDIO)
            p = next
            if (log) logged += n
        }
        assertEquals(listOf(1, 2, 4, 8, 16), logged)
        assertTrue("another reason has its own count", pacing.afterPull(p, PullReason.HOST_BACK).second)
    }

    @Test
    fun `twenty minutes of an unchanged dump answer cost at most 15 dumps, and the first hour 20, then 12 an hour`() {
        var p = SlowPacer()
        var now = 8_000L   // the fifth fast judge
        var dumps = 5
        val at = ArrayList<Long>()
        while (now < 3_600_000L * 2) {
            val paced = pacing.afterSlowJudge(p, LookupKind.DUMP, "x", now)
            p = paced.pacer
            now += paced.delayMs
            if (now < 3_600_000L * 2) { dumps++; at += now }
        }
        assertTrue("20 min: ${at.count { it <= 1_200_000L } + 5}", at.count { it <= 1_200_000L } + 5 <= 15)
        assertEquals("first hour", 20, 5 + at.count { it <= 3_600_000L })
        assertEquals("second hour", 12, at.count { it > 3_600_000L })
    }

    @Test
    fun `a live answer that stops changing is pulled no faster than every 10 seconds, a changed one gets the fast retry again`() {
        var p = pacing.afterSlowJudge(SlowPacer(), LookupKind.LIVE, "k", 100_000L).pacer
        assertEquals("first sight of the answer", 1_400L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 100_100L))
        p = pacing.afterSlowJudge(p, LookupKind.LIVE, "k", 101_500L).pacer   // the pulled judge: the same answer
        assertEquals("the answer did not change", 9_900L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 101_600L))
        assertEquals(0L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 120_000L))
        p = pacing.afterSlowJudge(p, LookupKind.LIVE, "other", 111_500L).pacer
        assertEquals("a changed answer", 1_400L, pacing.pullDelayMs(p, PullReason.NEW_AUDIO, 111_600L))
        assertEquals("a host that is back is never held back", 0L, pacing.pullDelayMs(pacing.afterSlowJudge(p, LookupKind.LIVE, "other", 113_000L).pacer, PullReason.HOST_BACK, 113_001L))
    }

    @Test
    fun `a callback every 200 ms for 20 minutes with a pinned live answer costs at most 125 judges`() {
        var p = SlowPacer()
        var due = 8_000L
        var judges = 0
        var t = 0L
        while (t < 1_200_000L) {
            t += 200L
            due = minOf(due, t + pacing.pullDelayMs(p, PullReason.NEW_AUDIO, t))
            if (t >= due) {
                judges++
                val paced = pacing.afterSlowJudge(p, LookupKind.LIVE, "k", t)
                p = paced.pacer
                due = t + paced.delayMs
            }
        }
        assertTrue("judges in 20 minutes: $judges", judges <= 125)
        assertTrue("it keeps judging: $judges", judges >= 100)
    }

    @Test
    fun `a lookup that gave no answer is flat and moves neither the gap nor the answer it compares with`() {
        var p = pacing.afterSlowJudge(SlowPacer(), LookupKind.DUMP, "x", 0L).pacer
        repeat(30) { p = pacing.afterSlowJudge(p, LookupKind.NO_ANSWER, null, 10_000L * (it + 1)).pacer }
        assertEquals(10_000L, pacing.afterSlowJudge(p, LookupKind.NO_ANSWER, null, 400_000L).delayMs)
        assertEquals("the gap is where the last real answer left it", 10_000L, p.gapMs)
        assertEquals(20_000L, pacing.afterSlowJudge(p, LookupKind.DUMP, "x", 410_000L).delayMs)
    }
}
