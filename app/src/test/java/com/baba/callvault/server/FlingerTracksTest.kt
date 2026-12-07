/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #523 (matrix 5.2 item 3): AudioFlinger's record-track rows as typed lines, from the row shape in a field log (edmitrix #28). */
class FlingerTracksTest {
    private val dump = """
        Output thread 0x1234
        Tracks of which 3 are active
        Active  Id Client Session Port Id  S  Flags   Format Chn mask  SRate Source  Server FrmCnt FrmRdy Sil
        yes 1136 20054/ 10534 54905 1085 A 0x1 00000001 00000010 48000 7 00004B00 3840 0 s
        yes 1137 20054/ 2000 54906 1086 A 0x1 00000001 00000010 48000 1 00004B00 3840 0 n
         no 1138 20054/ 10580 54907 1087 I 0x1 00000001 00000010 8000 6 00004B00 960 0 n
        Effect Chains
    """.trimIndent()

    @Test fun `each track row becomes one line with its uid, source, silenced flag and time`() {
        val l = FlingerTracks.lines(dump, A11yWord.FIRST_MUTE, 8_000).map { it.render() }
        assertEquals(
            listOf(
                "VoIP a11y flinger track FIRST_MUTE: uid 10534 source 7 silenced=TRUE at 8000ms",
                "VoIP a11y flinger track FIRST_MUTE: uid 2000 source 1 silenced=FALSE at 8000ms",
                "VoIP a11y flinger track FIRST_MUTE: uid 10580 source 6 silenced=FALSE at 8000ms",
            ),
            l,
        )
    }

    @Test fun `a dump that cannot be read, or whose rows do not read that way, is one line saying so`() {
        assertEquals("VoIP a11y flinger tracks CALL_END: TRACKS_UNREADABLE at 5ms", FlingerTracks.lines(null, A11yWord.CALL_END, 5).single().render())
        assertEquals("VoIP a11y flinger tracks CALL_END: TRACKS_NO_ROWS at 5ms", FlingerTracks.lines("Output thread\nnothing useful", A11yWord.CALL_END, 5).single().render())
    }

    @Test fun `more rows than the cap give the cap's rows and one capped line`() {
        val many = (1..20).joinToString("\n") { "yes $it 1/ ${10_000 + it} 5 5 A 0x1 1 1 48000 7 00004B00 3840 0 n" }
        val l = FlingerTracks.lines(many, A11yWord.CALL_END, 1).map { it.render() }
        assertEquals(FlingerTracks.MAX_ROWS + 1, l.size)
        assertTrue(l.last().contains("TRACKS_CAPPED"))
        assertTrue(l.none { it.contains("CAP_DIAG") })
    }

    @Test fun `closing out a look that is still reading returns at once and says TRACKS_LATE`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val out = java.util.concurrent.CopyOnWriteArrayList<String>()
        val look = FlingerTracks.snapshot(A11yWord.CALL_END, { System.nanoTime() }, { out += it.render() }, read = { release.await(10, java.util.concurrent.TimeUnit.SECONDS); dump })!!
        val t0 = System.nanoTime()
        look.closeOut({ System.nanoTime() }, { out += it.render() })
        val tookMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("closeOut waited ${tookMs}ms on a slow dump", tookMs < 200)
        assertEquals(1, out.count { it.contains("TRACKS_LATE") })
        assertTrue(out.single().startsWith("VoIP a11y flinger tracks CALL_END: TRACKS_LATE at "))
        release.countDown()
    }

    @Test fun `a look that finished before the close-out adds no late line`() {
        val out = java.util.concurrent.CopyOnWriteArrayList<String>()
        val look = FlingerTracks.snapshot(A11yWord.CALL_END, { System.nanoTime() }, { out += it.render() }, read = { dump })!!
        look.thread.join(5_000)
        look.closeOut({ System.nanoTime() }, { out += it.render() })
        assertEquals(3, out.size)
        assertTrue(out.none { it.contains("TRACKS_LATE") })
    }

    @Test fun `the stop path never joins the end look`() {
        val src = java.io.File("src/main/java/com/baba/callvault/server/VoipCaptureSession.kt").readText()
        val stop = src.substringAfter("override fun stop()").substringBefore("private fun cleanupPartial")
        assertTrue("stop() must not wait on the track dump", !stop.contains("FlingerTracks.JOIN_MS") && !Regex("endTracks|endLook\\??\\.thread|\\.join\\(FlingerTracks").containsMatchIn(stop))
        assertTrue("stop() must close the look out", stop.contains("closeOut"))
    }
}
