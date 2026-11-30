/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.OtherCaptures.Reading
import com.baba.callvault.server.OtherCaptures.Retake
import com.baba.callvault.server.VoipCallCandidates.RawCap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** G03 design §5.3 (#390, N1): "the call app holds the mic" and the re-take table, row by row. */
class OtherCapturesTest {

    private val own = 2000

    private fun cap(uid: Int, source: Int, silenced: Boolean? = false) = RawCap(uid, source, silenced)

    @Test
    fun `an unreadable list is unread, never nobody`() {
        assertSame(Reading.Unread, OtherCaptures.read(null, own))
    }

    @Test
    fun `an anonymised uid makes the whole read unread`() {
        assertSame(Reading.Unread, OtherCaptures.read(listOf(cap(-1, VoipCallCandidates.SOURCE_MIC)), own))
        // The other entries cannot vouch for the hidden one.
        assertSame(Reading.Unread, OtherCaptures.read(listOf(cap(own, 1), cap(-1, 1)), own))
    }

    @Test
    fun `no captures, only our own and platform captures read as nobody else`() {
        assertSame(Reading.None, OtherCaptures.read(emptyList(), own))
        assertSame(Reading.None, OtherCaptures.read(listOf(cap(own, VoipCallCandidates.SOURCE_VOICE_COMMUNICATION)), own))
        assertSame(Reading.None, OtherCaptures.read(listOf(cap(1041, VoipCallCandidates.SOURCE_MIC)), own))
    }

    @Test
    fun `a hotword detector and the echo reference never count`() {
        val onlyThose = listOf(cap(10111, VoipCallCandidates.SOURCE_HOTWORD), cap(10222, VoipCallCandidates.SOURCE_ECHO_REFERENCE))
        assertSame(Reading.None, OtherCaptures.read(onlyThose, own))
    }

    @Test
    fun `any other source of another app counts, the plain MIC of Samsung WhatsApp included (N1)`() {
        val sources = mapOf(
            VoipCallCandidates.SOURCE_VOICE_COMMUNICATION to OtherCaptures.Source.VC,
            VoipCallCandidates.SOURCE_MIC to OtherCaptures.Source.MIC,
            VoipCallCandidates.SOURCE_DEFAULT to OtherCaptures.Source.DEFAULT,
            VoipCallCandidates.SOURCE_CAMCORDER to OtherCaptures.Source.CAMCORDER,
            VoipCallCandidates.SOURCE_UNPROCESSED to OtherCaptures.Source.UNPROCESSED,
            VoipCallCandidates.SOURCE_VOICE_PERFORMANCE to OtherCaptures.Source.PERFORMANCE,
            VoipCallCandidates.SOURCE_VOICE_RECOGNITION to OtherCaptures.Source.RECOGNITION,
            VoipCallCandidates.SOURCE_REMOTE_SUBMIX to OtherCaptures.Source.SUBMIX,
            42 to OtherCaptures.Source.OTHER,
        )
        for ((raw, named) in sources) {
            assertEquals("source $raw", Reading.Live(10304, named), OtherCaptures.read(listOf(cap(10304, raw)), own))
        }
    }

    @Test
    fun `a capture another app has had silenced still counts as live`() {
        assertEquals(Reading.Live(10304, OtherCaptures.Source.MIC), OtherCaptures.read(listOf(cap(10304, 1, silenced = true)), own))
    }

    @Test
    fun `a live app capture among ignored ones is found`() {
        val list = listOf(cap(own, 1), cap(10111, VoipCallCandidates.SOURCE_HOTWORD), cap(10400, 7))
        assertEquals(Reading.Live(10400, OtherCaptures.Source.VC), OtherCaptures.read(list, own))
    }

    @Test
    fun `the table of 5-3, every row`() {
        // READ_EMPTY: a re-take only when our record is silenced or Android will not say.
        assertEquals(Retake.RETAKE, OtherCaptures.decide(Reading.None, true))
        assertEquals(Retake.RETAKE, OtherCaptures.decide(Reading.None, null))
        assertEquals(Retake.PAUSE, OtherCaptures.decide(Reading.None, false))
        // Another app's capture, any source, silenced flag of ours whatever it says: never.
        for (silenced in listOf(true, false, null)) {
            assertEquals(Retake.OTHER_LIVE, OtherCaptures.decide(Reading.Live(10304, OtherCaptures.Source.MIC), silenced))
            assertEquals(Retake.OTHER_LIVE, OtherCaptures.decide(Reading.Live(10304, OtherCaptures.Source.VC), silenced))
            assertEquals(Retake.OTHER_UNREAD, OtherCaptures.decide(Reading.Unread, silenced))
        }
    }

    @Test
    fun `no row with another app live or unread ever re-takes`() {
        val others = listOf(Reading.Unread, Reading.Live(10001, OtherCaptures.Source.VC), Reading.Live(10001, OtherCaptures.Source.MIC))
        for (o in others) for (silenced in listOf(true, false, null)) {
            assertEquals(false, OtherCaptures.decide(o, silenced) == Retake.RETAKE)
        }
    }

    @Test
    fun `the debug hook forces the reading and a real read runs without it`() {
        assertSame(Reading.None, OtherCaptures.fromFault("absent"))
        assertEquals(Reading.Live(10_999, OtherCaptures.Source.VC), OtherCaptures.fromFault("live_vc"))
        assertEquals(Reading.Live(10_999, OtherCaptures.Source.VC), OtherCaptures.fromFault("silenced"))
        assertEquals(Reading.Live(10_999, OtherCaptures.Source.MIC), OtherCaptures.fromFault("live_mic"))
        assertSame(Reading.Unread, OtherCaptures.fromFault("unread"))
        assertNull(OtherCaptures.fromFault(null))
        assertNull(OtherCaptures.fromFault("garbage"))
    }

    // ---- the probe ----

    @Test
    fun `an unread answer is not asked again inside the gap, and the answer in between is unread`() {
        var now = 0L
        var reads = 0
        val probe = OtherCaptures.Probe(others = { reads++; Reading.Unread }, nowMs = { now }, unreadGapMs = 1_000)
        assertSame(Reading.Unread, probe.reading())
        now = 500
        assertSame(Reading.Unread, probe.reading())
        assertEquals(1, reads)
        now = 1_000
        probe.reading()
        assertEquals(2, reads)
    }

    @Test
    fun `a nobody-else answer is never reused, because a stale one could mute the user`() {
        var now = 0L
        var reads = 0
        var answer: Reading = Reading.None
        val probe = OtherCaptures.Probe(others = { reads++; answer }, nowMs = { now })
        assertSame(Reading.None, probe.reading())
        answer = Reading.Live(10304, OtherCaptures.Source.MIC)
        now = 1
        assertEquals(answer, probe.reading())
        assertEquals(2, reads)
    }

    @Test
    fun `a read that throws is unread`() {
        val probe = OtherCaptures.Probe(others = { throw IllegalStateException("binder died") })
        assertSame(Reading.Unread, probe.reading())
    }

    @Test
    fun `the two debug hooks parse as text values and own-silenced forces its flag`() {
        val set = DebugFaults.parse("voip_callapp_capture=live_mic,voip_own_silenced=null", debug = true)
        assertEquals("live_mic", set.text(DebugFaults.Fault.VOIP_CALLAPP_CAPTURE))
        assertEquals(DebugFaults.OwnSilenced.Forced(null), DebugFaults.ownSilenced(set))
        assertEquals(DebugFaults.OwnSilenced.Forced(true), DebugFaults.ownSilenced(DebugFaults.parse("voip_own_silenced=true", debug = true)))
        assertEquals(DebugFaults.OwnSilenced.Forced(false), DebugFaults.ownSilenced(DebugFaults.parse("voip_own_silenced=false", debug = true)))
        assertSame(DebugFaults.OwnSilenced.None, DebugFaults.ownSilenced(DebugFaults.parse("voip_own_silenced=maybe", debug = true)))
        assertSame(DebugFaults.OwnSilenced.None, DebugFaults.ownSilenced(DebugFaults.NONE))
        assertSame(DebugFaults.OwnSilenced.None, DebugFaults.ownSilenced(DebugFaults.parse("voip_own_silenced=true", debug = false)))
    }
}
