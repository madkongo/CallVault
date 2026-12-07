/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap
import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522: the safety guard fires on the first silenced reading of the CURRENT call app's ACTIVE capture, and on nothing else. */
class CallAppGuardTest {
    private val telegram = 10500
    private val whatsapp = 10417
    private val mic = VoipCallCandidates.SOURCE_MIC

    // ---- the field fact: Motorola edge 70 fusion, WhatsApp's paused MIC capture beside a Telegram call ----
    // AudioFlinger: `no 10443 6846/ 10417 ... 48000 1 ... n` (not active, source 1, uid 10417)

    private val whatsappPausedAndSilenced = RawCap(whatsapp, mic, silenced = true, active = false)

    @Test fun `a paused silenced capture of another app is not the call app capturing`() {
        val reading = OtherCaptures.read(listOf(whatsappPausedAndSilenced), ownUid = 2000, callUid = telegram)
        assertTrue(reading.toString(), reading === OtherCaptures.Reading.None)
    }

    @Test fun `an active capture of another app does not count once the call app is known`() {
        val reading = OtherCaptures.read(listOf(RawCap(whatsapp, mic, false, active = true)), ownUid = 2000, callUid = telegram)
        assertTrue(reading === OtherCaptures.Reading.None)
    }

    @Test fun `the call app's own active capture still counts, and a paused one of its own does not`() {
        assertEquals(OtherCaptures.Reading.Live(telegram, mic), OtherCaptures.read(listOf(RawCap(telegram, mic, false, active = true)), 2000, telegram))
        assertTrue(OtherCaptures.read(listOf(RawCap(telegram, mic, true, active = false)), 2000, telegram) === OtherCaptures.Reading.None)
    }

    @Test fun `with no call uid known an active capture still counts as before, a paused one never`() {
        assertEquals(OtherCaptures.Reading.Live(whatsapp, mic), OtherCaptures.read(listOf(RawCap(whatsapp, mic, false, active = true)), 2000))
        assertTrue(OtherCaptures.read(listOf(whatsappPausedAndSilenced), 2000) === OtherCaptures.Reading.None)
    }

    @Test fun `the call app silenced reading ignores a background capture silenced by an app-op`() {
        val caps = listOf(RawCap(telegram, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION, false, active = true), whatsappPausedAndSilenced)
        assertEquals(false, CallAppCaptures.silenced(caps, telegram))
        // Even when the call app were not capturing at all: the other app's silenced capture is not the answer.
        assertNull(CallAppCaptures.silenced(listOf(whatsappPausedAndSilenced), telegram))
        assertNull(CallAppCaptures.silenced(listOf(RawCap(whatsapp, mic, true, active = true)), telegram))
    }

    @Test fun `the guard does not act on that line, however often it is read`() {
        val g = CallAppGuard()
        repeat(5) { assertEquals(CallAppGuard.Step.NOTHING, g.onReading(CallAppCaptures.silenced(listOf(whatsappPausedAndSilenced), telegram), userMuted = false)) }
    }

    @Test fun `an unknown call uid never fires the guard`() {
        assertNull(CallAppCaptures.silenced(listOf(RawCap(whatsapp, mic, true, active = true)), uid = -1))
    }

    @Test fun `a paused silenced extra capture beside the live one of the call app does not fire`() {
        val caps = listOf(RawCap(telegram, mic, false, active = true), RawCap(telegram, mic, true, active = false))
        assertEquals(false, CallAppCaptures.silenced(caps, telegram))
    }

    @Test fun `all active captures of the call app silenced is the harm`() {
        val caps = listOf(RawCap(telegram, mic, true, active = true), RawCap(telegram, 7, true, active = null))
        assertEquals(true, CallAppCaptures.silenced(caps, telegram))
    }

    // ---- the state machine ----

    @Test fun `the first silenced reading while not muted acts at once`() {
        assertEquals(CallAppGuard.Step.ACT, CallAppGuard().onReading(true, userMuted = false))
    }

    @Test fun `an unreadable mute counts as not muted, a mute holds the guard`() {
        assertEquals(CallAppGuard.Step.ACT, CallAppGuard().onReading(true, userMuted = null))
        assertEquals(CallAppGuard.Step.NOTHING, CallAppGuard().onReading(true, userMuted = true))
    }

    @Test fun `silenced again after the re-open gives up, and giving up is final`() {
        val g = CallAppGuard()
        assertEquals(CallAppGuard.Step.ACT, g.onReading(true, false)); g.reopened()
        assertEquals(CallAppGuard.Step.GIVE_UP, g.onReading(true, false))
        assertTrue(g.isGivenUp)
        assertEquals(CallAppGuard.Step.NOTHING, g.onReading(true, false))
    }

    @Test fun `a clean reading after the re-open ends that episode, a later silencing acts again`() {
        val g = CallAppGuard()
        g.onReading(true, false); g.reopened()
        assertEquals(CallAppGuard.Step.NOTHING, g.onReading(false, false))
        assertEquals(CallAppGuard.Step.ACT, g.onReading(true, false))
    }

    // ---- the runner ----

    private class Fake(var caps: List<RawCap>? = emptyList(), var reassertOn: Boolean = true, var reopens: Boolean = true) : NearGuard.Actions {
        val calls = ArrayList<String>()
        override fun releaseNear() { calls += "release" }
        override fun reassert(): Boolean { calls += "reassert"; return reassertOn }
        override fun reopen(): Boolean { calls += "reopen"; return reopens }
        override fun giveUp(uid: Int) { calls += "giveup:$uid" }
    }

    private val lines = ArrayList<SafeLine>()
    private fun runner(f: Fake, muted: Boolean? = false) =
        NearGuard(CallAppGuard(), { f.caps }, { telegram }, { muted }, f) { lines += it }

    private val silencedCall = listOf(RawCap(telegram, mic, true, active = true))

    @Test fun `the sequence is release, re-assert once, re-open`() {
        val f = Fake(silencedCall)
        assertTrue(runner(f).tick(0) { null })
        assertEquals(listOf("release", "reassert", "reopen"), f.calls)
    }

    @Test fun `a list that will not come back gives up after the release, with no re-open`() {
        val f = Fake(silencedCall, reassertOn = false)
        runner(f).tick(0) { null }
        assertEquals(listOf("release", "reassert", "giveup:$telegram"), f.calls)
    }

    @Test fun `a re-open that fails gives up`() {
        val f = Fake(silencedCall, reopens = false)
        runner(f).tick(0) { null }
        assertEquals(listOf("release", "reassert", "reopen", "giveup:$telegram"), f.calls)
    }

    @Test fun `a second silenced reading after the re-open gives up`() {
        val f = Fake(silencedCall)
        val r = runner(f)
        r.tick(0) { null }
        f.calls.clear()
        assertTrue(r.tick(300) { null })
        assertEquals(listOf("release", "giveup:$telegram"), f.calls)
    }

    @Test fun `the check after a capture start is due soon and is never skipped by a budget`() {
        val f = Fake(emptyList())
        val r = runner(f)
        r.tick(0) { null }
        assertFalse(r.due(500))
        r.soon(500)
        assertFalse(r.due(700))
        assertTrue("due 250 ms after the start, whatever happened before", r.due(750))
        // Many re-takes in a row: each one makes the next reading due 250 ms later, none is refused.
        for (i in 1..30) { r.soon(1_000L * i); assertTrue(r.due(1_000L * i + 250)) }
    }

    @Test fun `an unreadable list of captures is unknown and does nothing`() {
        val f = Fake(null)
        assertFalse(runner(f).tick(0) { null })
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `changes of the call app capture are logged once each, with the near flag`() {
        val f = Fake(listOf(RawCap(telegram, mic, false, active = true)))
        val r = runner(f)
        r.tick(0) { false }
        r.tick(1_000) { false }
        f.caps = emptyList()
        r.tick(2_000) { true }
        val text = lines.map { it.render() }
        assertEquals(
            listOf(
                "VoIP a11y near capture silenced=FALSE at 0ms",
                "VoIP a11y call app capture APPEARED: uid $telegram source 1 silenced=FALSE at 0ms",
                "VoIP a11y near capture silenced=TRUE at 2000ms",
                "VoIP a11y call app capture ENDED: uid $telegram source 1 silenced=FALSE at 2000ms",
            ),
            text,
        )
    }

    // ---- BabApps #523: what the call app's mic capture did, and when ----

    @Test fun `a source change of the call app capture is one line with the time it happened`() {
        val f = Fake(listOf(RawCap(telegram, 7, false, active = true)))
        val r = runner(f)
        r.tick(0) { false }
        f.caps = listOf(RawCap(telegram, 1, false, active = true))
        r.tick(8_500) { false }
        r.tick(9_500) { false }
        val text = lines.map { it.render() }.filter { it.contains("call app capture") }
        assertEquals(
            listOf(
                "VoIP a11y call app capture APPEARED: uid $telegram source 7 silenced=FALSE at 0ms",
                "VoIP a11y call app capture CHANGED: uid $telegram source 1 silenced=FALSE at 8500ms",
            ),
            text,
        )
    }

    @Test fun `the route of our near capture is said on the first reading and on each change, never twice`() {
        val f = Fake(emptyList())
        val r = runner(f)
        var route: NearGuard.NearRoute? = NearGuard.NearRoute(15, "bottom")
        r.tick(0, { route }) { false }
        r.tick(1_000, { route }) { false }
        route = NearGuard.NearRoute(15, "back")
        r.tick(2_000, { route }) { false }
        route = NearGuard.NearRoute(7, "00:11:22:33:44:55")
        r.tick(3_000, { route }) { false }
        route = null
        r.tick(4_000, { route }) { false }
        r.tick(5_000, { route }) { false }
        assertEquals(
            listOf(
                "VoIP a11y near capture route: device type 15 mic MIC_BOTTOM at 0ms",
                "VoIP a11y near capture route: device type 15 mic MIC_BACK at 2000ms",
                "VoIP a11y near capture route: device type 7 mic MIC_NONE at 3000ms",
                "VoIP a11y near capture route: device type -1 mic MIC_NONE at 4000ms",
            ),
            lines.map { it.render() }.filter { it.contains("route") },
        )
    }

    @Test fun `a Bluetooth address or an unknown mic name is never printed`() {
        val f = Fake(emptyList())
        val r = runner(f)
        r.tick(0, { NearGuard.NearRoute(15, "Dana-phone 0544557278") }) { false }
        val text = lines.joinToString("\n") { it.render() }
        assertTrue(text, text.contains("mic MIC_OTHER"))
        assertFalse(text, text.contains("Dana") || text.contains("0544"))
    }

    private val unresolved = { -1 }
    private fun unresolvedRunner(f: Fake) = NearGuard(CallAppGuard(), { f.caps }, unresolved, { false }, f) { lines += it }

    @Test fun `with no call app uid every other app capture is listed once with its source, flags and time`() {
        val f = Fake(listOf(RawCap(10394, 7, false, active = true), RawCap(10580, 6, null, active = false), RawCap(2000, 1, false, active = true), RawCap(1041, 1, false, active = true)))
        val r = unresolvedRunner(f)
        r.tick(0) { false }
        r.tick(1_000) { false }
        assertEquals(
            listOf(
                "VoIP a11y other capture APPEARED: uid 10394 source 7 silenced=FALSE active=TRUE at 0ms",
                "VoIP a11y other capture APPEARED: uid 10580 source 6 silenced=NULL active=FALSE at 0ms",
            ),
            lines.map { it.render() }.filter { it.contains("other capture") },
        )
    }

    @Test fun `an other capture that changes or ends is said once more, and a quiet call says nothing more`() {
        val f = Fake(listOf(RawCap(10394, 7, false, active = true)))
        val r = unresolvedRunner(f)
        r.tick(0) { false }
        f.caps = listOf(RawCap(10394, 1, true, active = true))
        r.tick(1_000) { false }
        f.caps = emptyList()
        r.tick(2_000) { false }
        r.tick(3_000) { false }
        assertEquals(
            listOf(
                "VoIP a11y other capture APPEARED: uid 10394 source 7 silenced=FALSE active=TRUE at 0ms",
                "VoIP a11y other capture CHANGED: uid 10394 source 1 silenced=TRUE active=TRUE at 1000ms",
                "VoIP a11y other capture ENDED: uid 10394 source 1 silenced=FALSE active=FALSE at 2000ms",
            ),
            lines.map { it.render() }.filter { it.contains("other capture") },
        )
    }

    @Test fun `other captures that keep flickering cannot use more than their own cap, nor starve the guard lines`() {
        val f = Fake(emptyList())
        val r = unresolvedRunner(f)
        for (i in 0 until 100) {
            f.caps = listOf(RawCap(10_000 + i, 1, false, active = true))
            r.tick(i * 1_000L) { false }
        }
        assertEquals(NearGuard.MAX_OTHER_LINES, lines.count { it.render().contains("other capture") })
        assertTrue(lines.size < 60)
    }

    @Test fun `with a known call app the bystander captures are not listed`() {
        val f = Fake(listOf(RawCap(telegram, 1, false, active = true), RawCap(10580, 6, null, active = true)))
        runner(f).tick(0) { false }
        assertTrue(lines.none { it.render().contains("other capture") })
    }

    @Test fun `the guard gives up after two release and re-open cycles even when each one cleared`() {
        val g = CallAppGuard()
        repeat(CallAppGuard.MAX_CYCLES) {
            assertEquals(CallAppGuard.Step.ACT, g.onReading(true, false)); g.reopened()
            assertEquals(CallAppGuard.Step.NOTHING, g.onReading(false, false))
        }
        assertEquals(CallAppGuard.Step.GIVE_UP, g.onReading(true, false))
        assertTrue(g.isGivenUp)
    }

    @Test fun `both silenced is a third party, so no action and nothing counted`() {
        val g = CallAppGuard()
        repeat(5) { assertEquals(CallAppGuard.Step.THIRD_PARTY, g.onReading(true, false, nearSilenced = true)) }
        assertEquals("the cap is untouched", CallAppGuard.Step.ACT, g.onReading(true, false, nearSilenced = false))
    }

    @Test fun `an unknown near flag still lets the guard act so the user is never left cut`() {
        assertEquals(CallAppGuard.Step.ACT, CallAppGuard().onReading(true, false, nearSilenced = null))
    }

    @Test fun `when our near is silenced too the guard releases nothing and says so once`() {
        val f = Fake(silencedCall)
        val r = runner(f)
        assertFalse(r.tick(0) { true })
        assertFalse(r.tick(1_000) { true })
        assertTrue(f.calls.isEmpty())
        assertEquals(1, lines.count { it.render().contains("THIRD_PARTY") })
    }

    @Test fun `an unreadable capture list is said, at most once per ten seconds`() {
        val f = Fake(caps = null)
        val r = runner(f)
        r.tick(0) { false }; r.tick(1_000) { false }; r.tick(11_000) { false }
        assertEquals(2, lines.count { it.render().contains("CAPS_UNREADABLE") })
    }

    @Test fun `an unknown call uid is said once and the guard cannot act`() {
        val f = Fake(silencedCall)
        val r = NearGuard(CallAppGuard(), { f.caps }, { -1 }, { false }, f) { lines += it }
        r.tick(0) { false }; r.tick(1_000) { false }
        assertEquals(1, lines.count { it.render().contains("UID_UNKNOWN") })
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `a flag the platform will not answer is printed as NULL, never as false`() {
        val f = Fake(listOf(RawCap(telegram, mic, null, active = true)))
        runner(f).tick(0) { null }
        val text = lines.joinToString("\n") { it.render() }
        assertTrue(text, text.contains("near capture silenced=NULL at 0ms"))
        assertTrue(text, text.contains("silenced=NULL") && !text.contains("capture APPEARED: uid $telegram source 1 silenced=FALSE"))
    }
}
