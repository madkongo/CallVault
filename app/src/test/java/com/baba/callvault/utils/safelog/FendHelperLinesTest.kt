/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.health.DeadChannelTally
import com.baba.callvault.services.recording.CallHoldProbe
import com.baba.callvault.system.diagnostics.MicOpDiagnostics
import com.baba.callvault.utils.safelog.templates.MicHealLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #484 F-end, stage B: the typed forms of the helper seams the call path will move to (call-state read, dead-channel tally, mic diagnostics). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FendHelperLinesTest {

    private fun phone(ringing: Int, fg: Int, bg: Int) = "  mRingingCallState=$ringing\n  mForegroundCallState=$fg\n  mBackgroundCallState=$bg\n"

    @Test
    fun `the call-state read is typed per phone and never carries the raw text`() {
        val line = CallHoldProbe.describeRawLine(phone(0, 0, 2) + "  mCallIncomingNumber=+972501234567\n").render()
        assertEquals("1 phone(s): fg=0 bg=2 ringing=0", line)
        assertFalse(line, "972" in line)
    }

    @Test
    fun `an unreadable or unparseable call-state read says so without the text`() {
        assertEquals("unreadable", CallHoldProbe.describeRawLine(null).render())
        assertEquals("unreadable", CallHoldProbe.describeRawLine("   ").render())
        assertEquals("13 chars, not in the format the parser reads", CallHoldProbe.describeRawLine("call of Dana!").render())
    }

    @Test
    fun `the zero-run line names what it was read for`() {
        assertEquals(
            "call state read during a long zero run: 1 phone(s): fg=1 bg=0 ringing=0",
            CallHoldProbe.zeroRunReadLine(phone(0, 1, 0)).render(),
        )
    }

    @Test
    fun `the dead-channel tally returns the same text typed and as a string`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("cv_dead_channel", Context.MODE_PRIVATE).edit().clear().commit()
        val tally = DeadChannelTally(context)
        assertNull(tally.noteLine(1))
        val line = tally.noteLine(1)!!.render()
        assertEquals(
            "dead channel repeats: channel 1 was the dead side in 2 of the last 2 calls (structural if it is every call, a lost side if it is not)",
            line,
        )
        context.getSharedPreferences("cv_dead_channel", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `a running-for time is read from the appops shape and nothing else`() {
        assertEquals(101_110L, MicOpDiagnostics.runningForMs("+1m41s110ms"))
        assertEquals(5_000L, MicOpDiagnostics.runningForMs("+5s"))
        assertEquals(90_061_001L, MicOpDiagnostics.runningForMs("+1d1h1m1s1ms"))
        assertNull(MicOpDiagnostics.runningForMs("+"))
        assertNull(MicOpDiagnostics.runningForMs("1m41s"))
        assertNull(MicOpDiagnostics.runningForMs("+Dana Cohen"))
    }

    @Test
    fun `an op of another name or an unread time never prints the foreign text`() {
        val appops = "  Uid 2000:\n    Package com.android.shell:\n      RECORD_AUDIO (allow):\n          Running start at: +soon\n"
        assertEquals("RECORD_AUDIO running since an unread time", MicOpDiagnostics.shellOpsLine(appops).render())
    }

    @Test
    fun `the shell process list is capped and says how many more`() {
        val rows = (1..35).joinToString("\n") { "shell  ${9000 + it}  1 10:00:00 app_process / com.baba.callvault.server.RecorderServer /a" }
        val out = MicOpDiagnostics.shellProcessesLine("USER PID PPID STIME ARGS\n$rows").render()
        assertTrue(out, out.endsWith("... 5 more"))
        assertEquals(30, Regex(" pid=").findAll(out).count())
        assertFalse(out, "/a" in out)
    }

    @Test
    fun `a mic diag line carries its label and says unreadable for what it could not read`() {
        val known = MicOpDiagnostics.line(SafeLine.of(MicHealLines.MICDIAG_LABEL_CAPTURE_OPEN), null, null, null).render()
        assertEquals("mic diag [capture open]: audioMode=? shellMicOps=unreadable shellProcesses=unreadable", known)
    }
}
