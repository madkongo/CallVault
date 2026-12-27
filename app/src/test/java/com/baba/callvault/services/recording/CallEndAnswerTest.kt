/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.echo.OpeningLine
import com.baba.callvault.server.encoder.FinishLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #698, design D15: which of the recorder's two answers says what about a call. */
class CallEndAnswerTest {

    private fun levels(peak: Int) = CaptureLevels.wireText(CaptureLevels(2, 60_000L, peak, peak))
    private fun finish(id: Long = OWN, isDone: Boolean = true) =
        if (isDone) FinishLine.line(id, FinishLine.State.FINALISED, true, true) else FinishLine.line(id, FinishLine.State.UNFINALISED, null, null)
    private fun text(vararg lines: String) = lines.joinToString("\n")
    private val first = text(levels(1_000), "health at the stop", finish(isDone = false))

    @Test
    fun `a later answer with levels of its own is taken whole`() {
        val later = text(levels(2_000), "last health", OpeningLine.NONE, finish())
        val answer = CallEndAnswer.of(first, later, OWN)
        assertEquals(later, answer.text)
        assertEquals(later, answer.opening)
        assertFalse(answer.isOpeningLost)
    }

    @Test
    fun `a later answer without levels keeps its health lines and gets the first one's levels`() {
        val answer = CallEndAnswer.of(first, text("last health", finish()), OWN)
        assertEquals(1_000, CaptureLevels.parse(answer.text)?.peak0)
        assertEquals(text("last health", finish()), CaptureLevels.strip(answer.text!!))
    }

    @Test
    fun `a later answer with nothing but this call's end is no health`() {
        val later = text(OpeningLine.NONE, finish())
        val answer = CallEndAnswer.of(first, later, OWN)
        assertEquals(first, answer.text)
        assertEquals(later, answer.opening)
        assertFalse("its line was read", answer.isOpeningLost)
    }

    @Test
    fun `another call's answer says nothing about this one, and this one's opening line is lost`() {
        val later = text(levels(2_000), "their health", OpeningLine.NONE, finish(OWN + 1), FinishLine.previous(finish()))
        val answer = CallEndAnswer.of(first, later, OWN)
        assertEquals(first, answer.text)
        assertNull(answer.opening)
        assertTrue(answer.isOpeningLost)
        assertFalse("not when the first answer had it", CallEndAnswer.of(text(first, OpeningLine.NONE), later, OWN).isOpeningLost)
    }

    @Test
    fun `no later answer leaves the first, and no first leaves the later`() {
        assertEquals(first, CallEndAnswer.of(first, null, OWN).text)
        assertFalse(CallEndAnswer.of(first, null, OWN).isOpeningLost)
        assertEquals(finish(), CallEndAnswer.of(null, finish(), OWN).text)
    }

    private companion object { const val OWN = 41L }
}
