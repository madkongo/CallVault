/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.OtherCaptures
import com.baba.callvault.utils.safelog.Arg
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** G03 §5.3: the recorder's summary of skipped re-takes reaches the app's always-on log as a typed line with the same bytes. */
class RetakesSkippedTextTest {

    private val recorderLine = "VoIP near re-takes skipped: 3 quiet runs (2 while another app captured, 1 while other captures were unreadable); " +
        "the call app keeps its mic; last other capture: uid 10304 source MIC"

    @Test
    fun `the recorder line parses to a typed line that prints the same bytes`() {
        val arg: Arg = RecorderHealthText.quiet(recorderLine)!!
        assertEquals(recorderLine, arg.render())
    }

    @Test
    fun `the none-read form parses too`() {
        val line = recorderLine.replace("uid 10304 source MIC", "none read")
        assertEquals(line, RecorderHealthText.quiet(line)!!.render())
    }

    @Test
    fun `a source this build does not know prints as OTHER, never as read`() {
        val parsed = RecorderHealthText.quiet(recorderLine.replace("MIC", "SECRETWORD"))!!.render()
        assertEquals(recorderLine.replace("MIC", "OTHER"), parsed)
    }

    @Test
    fun `a line of another shape does not match`() {
        assertNull(RecorderHealthText.quiet("VoIP near re-takes skipped: lots"))
    }

    @Test
    fun `the summary is found among the capture health lines and nothing else is`() {
        val health = "VoIP sync summary x\n  $recorderLine \nVoIP near quiet runs: 1 quiet runs (1 checks), Android says not silenced: no re-take; longest 300ms (1 checks)"
        assertEquals(listOf(recorderLine), OtherCaptures.skippedLinesIn(health))
        assertEquals(emptyList<String>(), OtherCaptures.skippedLinesIn(null))
        assertNotNull(RecorderHealthText.quiet(OtherCaptures.skippedLinesIn(health).single()))
    }
}
