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

/** BabApps #523 (matrix 5.2 item 3): AudioFlinger's record-track rows as typed lines, from the row shape in a field log (a tester, #28). */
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

    // ---- the real format of the OnePlus 12 (CPH2581, Android 16), from the 2026-12-08 WhatsApp mute call ----

    private fun fixture(name: String): String =
        requireNotNull(javaClass.classLoader!!.getResourceAsStream("flinger/$name")) { "fixture missing: $name" }.bufferedReader().readText()

    @Test fun `the OnePlus 12 idle dump gives its one input row, read with the latency columns after Sil`() {
        val l = FlingerTracks.lines(fixture("op12-voip-tracks-idle.txt"), A11yWord.FIRST_MUTE, 18_715).map { it.render() }
        assertEquals(listOf("VoIP a11y flinger track FIRST_MUTE: uid 10394 source 1 silenced=FALSE at 18715ms"), l)
    }

    @Test fun `the OnePlus 12 dump taken at 12 s of the call gives the call app, the recorder far and the recorder near rows and no output track`() {
        val l = FlingerTracks.lines(fixture("op12-voip-tracks-12s-call.txt"), A11yWord.CALL_END, 40_503).map { it.render() }
        assertEquals(
            listOf(
                "VoIP a11y flinger track CALL_END: uid 10394 source 7 silenced=FALSE at 40503ms",
                "VoIP a11y flinger track CALL_END: uid 2000 source 8 silenced=FALSE at 40503ms",
                "VoIP a11y flinger track CALL_END: uid 2000 source 1 silenced=FALSE at 40503ms",
            ),
            l,
        )
    }

    @Test fun `the same dump as the debug log shows it, rows joined by a bar, reads the same`() {
        val joined = "| " + fixture("op12-voip-tracks-12s-call.txt").lines().filter { it.isNotBlank() }.joinToString(" | ") { it.trim() }
        assertTrue(joined.startsWith("| #") && joined.contains(" | yes "))
        val a = FlingerTracks.lines(joined, A11yWord.FIRST_MUTE, 1).map { it.render() }
        assertEquals(FlingerTracks.lines(fixture("op12-voip-tracks-12s-call.txt"), A11yWord.FIRST_MUTE, 1).map { it.render() }, a)
        assertEquals(3, a.size)
    }

    @Test fun `a row led by a bar reads, and a historical thread-log row led by a dash does not`() {
        val row = "yes 2279 681/ 10394 18209 2911 A 0x000 00000001 00000010 48000 7 00043440 2880 0 n 0.06 t"
        assertEquals(1, FlingerTracks.lines("| $row", A11yWord.FIRST_MUTE, 1).count { it.render().contains("uid 10394 source 7") })
        assertEquals("VoIP a11y flinger tracks FIRST_MUTE: TRACKS_NO_ROWS at 1ms", FlingerTracks.lines("- $row", A11yWord.FIRST_MUTE, 1).single().render())
    }

    @Test fun `an output-track row of the same dump is never read as an input row`() {
        val out = "2245     no   28881/  10510   17929    2863 I  0x000 00000001 00000003  44100  3   1  0  -inf   -60   -60     0          -14      false 00000000  28288   28288 I         0        0      false        false       new    0    0   0      0    0"
        assertEquals("VoIP a11y flinger tracks FIRST_MUTE: TRACKS_NO_ROWS at 1ms", FlingerTracks.lines(out, A11yWord.FIRST_MUTE, 1).single().render())
    }

    @Test fun `a look closed out as late says ONE line in all, its rows go to the late sink`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val out = java.util.concurrent.CopyOnWriteArrayList<String>()
        val late = java.util.concurrent.CopyOnWriteArrayList<String>()
        val look = FlingerTracks.snapshot(A11yWord.CALL_END, { System.nanoTime() }, { out += it.render() }, read = { release.await(10, java.util.concurrent.TimeUnit.SECONDS); "nothing useful" }, late = { late += it.render() })!!
        look.closeOut({ System.nanoTime() }, { out += it.render() })
        release.countDown()
        look.thread.join(5_000)
        assertEquals("one look, one always-on line: $out", 1, out.size)
        assertTrue(out.single().contains("TRACKS_LATE"))
        assertEquals(listOf("VoIP a11y flinger tracks CALL_END: TRACKS_NO_ROWS at"), late.map { it.substringBeforeLast(' ') })
    }

    // ---- the forms AOSP's RecordTrack::appendDump can print, made by changing ONE column of the real OnePlus 12 row ----

    private val realRow = "yes   2279     681/  10394   18209    2911  A  0x000 00000001 00000010  48000      7 00043440   2880      0   n    0.06 t"

    private fun one(row: String) = FlingerTracks.lines(row, A11yWord.FIRST_MUTE, 1).single().render()
    private val read7 = "VoIP a11y flinger track FIRST_MUTE: uid 10394 source 7 silenced=FALSE at 1ms"

    @Test fun `the real row itself reads`() = assertEquals(read7, one(realRow))

    @Test fun `a latency that is a word, unavail or new, reads`() {
        assertEquals(read7, one(realRow.replace("   0.06 t", "  unavail")))
        assertEquals(read7, one(realRow.replace("   0.06 t", "       new")))
    }

    @Test fun `a trailing letter that is s or n is not taken for Sil`() {
        assertEquals(read7, one(realRow.replace("0.06 t", "0.06 n")))
        assertEquals(read7.replace("FALSE", "TRUE"), one(realRow.replace("0   n    0.06 t", "0   s    0.06 s")))
    }

    @Test fun `a fast track led by F reads`() = assertEquals(read7, one("F  $realRow"))

    @Test fun `a source printed in hex reads, 10 as A and 1997 as 7CD`() {
        assertEquals(read7.replace("source 7", "source 10"), one(realRow.replace("48000      7", "48000      A")))
        assertEquals(read7.replace("source 7", "source 1997"), one(realRow.replace("48000      7", "48000    7CD")))
    }

    @Test fun `a row whose tail is none of those is dropped, not guessed`() {
        assertEquals("VoIP a11y flinger tracks FIRST_MUTE: TRACKS_NO_ROWS at 1ms", one(realRow.replace("0.06 t", "0.06 t extra")))
        assertEquals("VoIP a11y flinger tracks FIRST_MUTE: TRACKS_NO_ROWS at 1ms", one(realRow.replace("   0.06 t", "  bogus")))
    }
}
