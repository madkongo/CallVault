/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** G03-A r2 (Kotlin M1, A2-2): the TOO_LATE reason lives in its own field, per start attempt, never in the diagnostics slot. */
class StartRefusalsTest {

    @Test fun `a stale reason never relabels a later refusal - A too late, then B not armed, B is not too late`() {
        val r = StartRefusals()
        val beforeA = r.current()
        val a = r.begin()
        r.refuse(a, StartRefusals.TOO_LATE)
        assertTrue(StartRefusals.isTooLateFor(r.answer(), beforeA + 1))
        val beforeB = r.current()
        r.begin()   // B: refused "not armed", which writes no reason
        assertFalse(StartRefusals.isTooLateFor(r.answer(), beforeB + 1))
    }

    @Test fun `a reason is accepted only for the app's own attempt`() {
        val r = StartRefusals()
        val a = r.begin()
        r.refuse(a, StartRefusals.TOO_LATE)
        assertFalse(StartRefusals.isTooLateFor(r.answer(), a + 1))
        assertFalse(StartRefusals.isTooLateFor(r.answer(), null))
        assertFalse(StartRefusals.isTooLateFor(null, a))
        assertFalse(StartRefusals.isTooLateFor("garbage", a))
    }

    @Test fun `a refusal never touches a live capture's diagnostics or finish line`() {
        val slot = CaptureDiagnosticsSlot()
        slot.startAccepted(41L)
        val before = slot.value
        val r = StartRefusals()
        r.refuse(r.begin(), StartRefusals.TOO_LATE)
        assertEquals(before, slot.value)
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
            .resolve("com/baba/callvault/server/RecorderServiceImpl.kt").readText()
        val start = src.substringAfter("override fun startVoipRecording(").substringBefore("override fun ")
        assertFalse("the refusal is not written into the diagnostics slot", start.contains("captureHealth.startRefused"))
        assertTrue("every start clears the old reason first", start.indexOf("startRefusals.begin()") in 0 until start.indexOf("VoipAudioPolicy.isArmed"))
    }
}
