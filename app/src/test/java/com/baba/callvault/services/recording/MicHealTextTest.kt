/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import com.baba.callvault.server.RecorderBusy
import com.baba.callvault.server.RecordingConfigFact
import com.baba.callvault.server.ReleasedCapture
import com.baba.callvault.server.StrayReleaseReport
import com.baba.callvault.server.SuccessorSpawn
import com.baba.callvault.system.diagnostics.MicOpReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #484 R3B Row 1: the stuck-microphone heal's text. Every sample comes from the real producer: the dumpsys fixture through
 * MicOpReport, SuccessorSpawn.refusal for the recorder's refusals, StrayReleaseReport.encode/decode for the release report
 * (its decode turns `; , | : =` into `_`, so the labels below are what the app really reads).
 */
class MicHealTextTest {

    private fun fixture(name: String): String = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)).bufferedReader().readText()

    // ---- the running ops (dumpsys appops) ----

    @Test
    fun `the held ops of a real dumpsys keep their durations as milliseconds`() {
        val held = MicOpReport.heldMicOps(fixture("dumpsys_appops_mic_running.txt"))
        // The fixture has two running ops; only the shell's RECORD_AUDIO is a microphone op (the other is RECORD_AUDIO_OUTPUT of uid 10119).
        assertEquals(listOf("+53ms"), held.map { it.startedAt })
        assertEquals("+53ms", MicHealText.sinceList(held.map { it.startedAt }).render())
        assertEquals("+53ms, +9000ms", MicHealText.sinceList(listOf("+53ms", "+9s")).render())
    }

    @Test
    fun `every unit of the duration grammar adds up and any other token is a skeleton`() {
        assertEquals("+3723004ms", MicHealText.since("+1h2m3s4ms").render())
        assertEquals("+86400000ms", MicHealText.since("+1d").render())
        assertEquals("+60000ms", MicHealText.since("+1m").render())
        assertFalse(MicHealText.since("a secret word").render().contains("secret"))
        assertFalse(MicHealText.since("+").render().startsWith("+ms"))
        assertFalse(MicHealText.since("").render().contains("ms"))
    }

    @Test
    fun `at most six ops are listed`() {
        val seven = MicHealText.sinceList(List(7) { "+${it + 1}s" }).render()
        assertEquals(6, seven.split(", ").size)
    }

    // ---- the recorder's respawn answer ----

    private val ownApk = "/data/app/~~AbC12=/com.baba.callvault-xyz12=/base.apk"

    @Test
    fun `every refusal the recorder gives keeps its words`() {
        val refusals = listOf(
            SuccessorSpawn.refusal(false, null, ownApk, ownApk, "ab"),
            SuccessorSpawn.refusal(true, RecorderBusy.RECORDING_TEXT, ownApk, ownApk, "ab"),
            SuccessorSpawn.refusal(true, null, ownApk, ownApk, "not a nonce"),
            SuccessorSpawn.refusal(true, null, ownApk, "", "0123456789abcdef0123456789abcdef"),
        )
        for (why in refusals) assertEquals("refused: $why", MicHealText.answer("refused: $why").render())
        assertEquals("refused: a recording is running (a handoff started after the check)", MicHealText.answer("refused: a recording is running (a handoff started after the check)").render())
    }

    @Test
    fun `a stale apk refusal prints both paths as apk paths`() {
        val why = SuccessorSpawn.refusal(true, null, ownApk, "/data/app/~~Zz9=/com.baba.callvault-q1=/base.apk", "0123456789abcdef0123456789abcdef")!!
        assertTrue(SuccessorSpawn.isStaleApkRefusal("refused: $why"))
        assertEquals("refused: $why", MicHealText.answer("refused: $why").render())
        val foreign = MicHealText.answer("refused: stale apk: this recorder runs from /sdcard/evil.apk but the app is /sdcard/other.apk").render()
        assertEquals("refused: stale apk: this recorder runs from <apk> but the app is <apk>", foreign)
    }

    @Test
    fun `started keeps the pid and a failed start keeps the class and drops the message`() {
        assertEquals("started from pid=4242", MicHealText.answer("started from pid=4242").render())
        val failure = IllegalStateException("secret detail of the failure")
        val text = MicHealText.answer("refused: could not start the successor: ${failure.javaClass.simpleName}: ${failure.message}").render()
        assertEquals("refused: could not start the successor: IllegalStateException", text)
    }

    @Test
    fun `an answer no table knows is a skeleton and never an error`() {
        assertFalse(MicHealText.answer("refused: some new reason with secret words").render().contains("secret"))
        assertFalse(MicHealText.answer("something else entirely, secret").render().contains("secret"))
    }

    @Test
    fun `the app's own respawn reasons keep today's words`() {
        assertEquals("no successor within 10000 ms; the old recorder (started from pid=7) keeps running", MicHealText.noSuccessor(10_000, "started from pid=7").render())
        assertEquals(
            "after 1200 ms (arrival wait 700 ms); old recorder (started from pid=7) binder alive=false",
            MicHealText.arrived(1200, 700, "started from pid=7", false).render(),
        )
        assertEquals(
            "after 10500 ms (arrival wait ran out, the successor armed just after it); old recorder (started from pid=7) binder alive=true",
            MicHealText.arrived(10_500, null, "started from pid=7", true).render(),
        )
    }

    // ---- the in-place release report ----

    private fun decoded(report: StrayReleaseReport): StrayReleaseReport = checkNotNull(StrayReleaseReport.decode(report.encode()))

    private fun report(
        released: List<ReleasedCapture> = emptyList(),
        refused: String? = null,
        handoff: String? = null,
        after: List<RecordingConfigFact>? = emptyList(),
    ) = StrayReleaseReport(2000, 100, refused, setOf(7, 8), released, 1, listOf(RecordingConfigFact(2000, 100, 7, 1)), after, handoff)

    @Test
    fun `a report with nothing released and nothing left reads like describe did`() {
        val r = decoded(report())
        assertEquals(
            "recorder pid=100 uid=2000 released nothing; scrcpy children killed=1; own sessions=[7, 8]; recordings before=[uid=2000 pid=100 session=7 source=1] after=none",
            MicHealText.release(r).render(),
        )
        assertEquals(r.describe(), MicHealText.release(r).render())
    }

    @Test
    fun `every capture label the recorder opens is typed and the cleaned label is what the app reads`() {
        val labels = listOf(
            "VoIP far-party sink", "VoIP mic", "VoIP mic re-take", "self-test mic", "debug leak",
            "direct capture (source=7, ch=2)", "handoff (source=voice-call, ch=1)",
        )
        val r = decoded(report(released = labels.mapIndexed { i, l -> ReleasedCapture(l, 10 + i, i % 2 == 0, null) }))
        val line = MicHealText.release(r).render()
        for (typed in listOf("VoIP far-party sink(session=10, was started)", "VoIP mic(session=11)", "VoIP mic re-take(session=12, was started)", "self-test mic(session=13)", "debug leak(session=14, was started)",
            "direct capture (source=7, ch=2)(session=15)", "handoff (source=voice-call, ch=1)(session=16, was started)")) {
            assertTrue("$typed in $line", line.contains(typed))
        }
    }

    @Test
    fun `an unknown label or error text is a skeleton or a class, and the message is dropped`() {
        val r = decoded(report(released = listOf(ReleasedCapture("a label with secret words", 3, false, IllegalStateException::class.java.simpleName + ": secret message"))))
        val line = MicHealText.release(r).render()
        assertFalse(line, line.contains("secret"))
        assertTrue(line, line.contains("error=IllegalStateException"))
    }

    @Test
    fun `a refusal and the held handoff record keep their words`() {
        val refused = decoded(report(refused = RecorderBusy.RECORDING_TEXT, after = null))
        assertTrue(MicHealText.release(refused).render().contains(" refused: a recording is running; released nothing;"))
        assertTrue(MicHealText.release(refused).render().contains("after=unreadable"))
        val held = decoded(report(handoff = "held handoff record (held for 95 s)"))
        assertTrue(MicHealText.release(held).render().contains(" released the held handoff record (held for 95 s);"))
        val unknown = decoded(report(handoff = "held handoff record (held for an unknown time)"))
        assertTrue(MicHealText.release(unknown).render().contains(" released the held handoff record (held for an unknown time);"))
        val failed = decoded(report(handoff = "handoff release failed: IllegalStateException: secret"))
        val text = MicHealText.release(failed).render()
        assertTrue(text, text.contains(" released the handoff release failed: IllegalStateException;"))
        assertFalse(text.contains("secret"))
    }

    // ---- garbage ----

    @Test
    fun `64 KB of garbage ends in a skeleton or a bounded line, never a hang or a throw`() {
        val inputs = listOf("a".repeat(65_536), ("a".repeat(31) + " ").repeat(2048), "9".repeat(65_536), "refused: " + "x".repeat(65_536), "+" + "1h".repeat(30_000), "started from pid=" + "9".repeat(65_536))
        for (input in inputs) {
            assertTrue(MicHealText.answer(input).render().length < 5_000)
            assertTrue(MicHealText.since(input).render().length < 5_000)
            val r = decoded(report(released = listOf(ReleasedCapture(input.take(2000), 1, false, null))))
            assertTrue(MicHealText.release(r).render().length < 5_000)
        }
    }
}
