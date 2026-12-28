/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallEndLogTest {

    /** Review N21b: the always-on file is one entry per line, so a line handed in with breaks stays one entry. */
    @Test
    fun `a line with breaks is written as one line`() {
        assertEquals("health ok capture recovery: sink=normal", CallEndLog.singleLine("health ok\ncapture recovery: sink=normal"))
        assertEquals("a b", CallEndLog.singleLine("a\r\nb"))
        val root = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        val source = java.io.File(root, "com/baba/callvault/system/diagnostics/CallEndLog.kt").readText()
        // The cleaning (numbers, names, LAN addresses, content links) happens once, in the sink UsbDebuggingEvents.record; it is pinned
        // by AlwaysOnLogPrivacyTest. Here only that record() hands its one-line text to that sink.
        // G12-A1: with the call's event time, so a line posted from main keeps the moment it happened.
        assertTrue(Regex("""UsbDebuggingEvents\.record\(context, \w+\.of\(CallEndLines\.CALL_LINE, Arg\.line\(line\)\), at\)""").containsMatchIn(source))
    }

    @Test
    fun `a name keeps its timestamp marker and extension but not the contact`() {
        // G12-B0: the stamp is written as `stamp=<17 digits>.<ext>`, the form the redactor protects (brief correction 1).
        assertEquals(
            "stamp=20261110101010000.ogg dir=in",
            CallEndLog.safeName("20261110_101010.000+0200_in_Some Person.ogg"),
        )
        assertEquals(
            "stamp=20261110101010000.m4a dir=voip-WhatsApp",
            CallEndLog.safeName("20261110_101010.000+0200_voip-WhatsApp_Some Person.m4a"),
        )
        assertEquals("stamp=20261112143520000.ogg dir=in", CallEndLog.safeName("20261112_143520_in_Some Person.ogg"))
        assertEquals("stamp=20261112143520000.ogg", CallEndLog.safeName("2026-11-12_14-35-20_Some Person.ogg"))
    }

    @Test
    fun `a safe name passes both redactor targets unchanged`() {
        listOf(
            "20261110_101010.000+0200_in_Some Person.ogg", "20261110_101010.000%2B0200_out_Some Person.opus",
            "20261110_101010.000+0200_voip-WhatsApp_Some Person.m4a", "Some Person_+972501234567_20261110_101010.000+0200.ogg",
        ).forEach { name ->
            val line = "saved ${CallEndLog.safeName(name)} size=1 bytes"
            assertEquals(line, com.baba.callvault.utils.Redaction.clean(line, com.baba.callvault.utils.Redaction.Target.ALWAYS_ON))
            assertEquals(line, com.baba.callvault.utils.Redaction.clean(line, com.baba.callvault.utils.Redaction.Target.EXPORT, "salt"))
        }
    }

    @Test
    fun `a contact-first name is cut down to the timestamp too`() {
        val safe = CallEndLog.safeName("Some Person_+972501234567_20261110_101010.000+0200.ogg")
        assertEquals("stamp=20261110101010000.ogg", safe)
        assertFalse(safe.contains("Person"))
        assertFalse(safe.contains("972"))
    }

    @Test
    fun `a name with no timestamp leaks nothing`() {
        assertEquals("?.ogg", CallEndLog.safeName("Some Person.ogg"))
    }

    @Test
    fun `a failed catalog write names the exception and the elapsed time`() {
        val line = CallEndLog.catalogEnd(
            "20261110_101010.000+0200_in_Some Person.ogg", 11_700_000L, 4321L, IllegalStateException("db closed"),
        ).toString()
        assertTrue(line, line.contains("FAILED"))
        assertTrue(line, line.contains("IllegalStateException (at ")) // G12-B r3: class and our frame, never the message
        assertFalse(line, line.contains("db closed"))
        assertTrue(line, line.contains("elapsed=4321ms"))
        assertTrue(line, line.contains("size=11700000"))
        assertFalse(line, line.contains("Person"))
    }

    @Test
    fun `a good catalog write says done`() {
        val line = CallEndLog.catalogEnd("20261110_101010.000+0200_out.ogg", 10L, 12L, null).toString()
        assertTrue(line, line.startsWith("catalog write done"))
    }

    @Test
    fun `a row probe is only logged above the limit`() {
        assertNull(CallEndLog.slowRowProbe("20261110_101010.000+0200_in.ogg", 1L, CallEndLog.SLOW_ROW_PROBE_MS, 0L))
        val slow = CallEndLog.slowRowProbe("20261110_101010.000+0200_in.ogg", 5L, CallEndLog.SLOW_ROW_PROBE_MS + 1, 0L)?.toString()
        assertNotNull(slow)
        assertTrue(slow, slow!!.contains("length=5"))
    }

    @Test
    fun `the capture path is named for each way a call can be recorded`() {
        assertEquals("app-call mix (daemon)", CallEndLog.capturePathName(true, false, true, true))
        assertEquals("handoff (resilient)", CallEndLog.capturePathName(false, true, false, false))
        assertEquals("daemon direct AudioRecord", CallEndLog.capturePathName(false, false, true, true))
        assertEquals("daemon scrcpy (muxer)", CallEndLog.capturePathName(false, false, true, false))
        assertEquals("local scrcpy over ADB (muxer)", CallEndLog.capturePathName(false, false, false, false))
    }

    // --- GH89-6: a failed call start is written to the always-on file with its cause ---

    @Test
    fun `a failed start line carries the cause, whether the recorder was connected, and adbd`() {
        val line = CallEndLog.startFailed(
            failure = IllegalStateException("Neither the recorder daemon nor a direct ADB connection is available"),
            recorderConnected = false,
            adbd = "STOPPED",
        ).toString()
        assertTrue(line, line.startsWith("call start FAILED"))
        assertTrue(line, line.contains("call start FAILED: IllegalStateException (at ")) // G12-B r3: class and our frame
        assertFalse(line, line.contains("Neither the recorder daemon"))
        assertTrue(line, line.contains("recorderConnected=false"))
        assertTrue(line, line.contains("adbd=STOPPED"))
        assertFalse(line, line.contains("\n"))
    }

    @Test
    fun `the foreground service writes the failed start to the always-on file`() {
        val src = listOf(
            "src/main/java/com/baba/callvault/services/recording/RecordingForegroundService.kt",
            "app/src/main/java/com/baba/callvault/services/recording/RecordingForegroundService.kt",
        ).map(::File).first { it.exists() }.readText()
        val catchAt = src.indexOf("AppLogger.e(TAG, \"Failed to start recording session.\", e)")
        assertTrue(catchAt > 0)
        assertTrue(GuardKit.restOfBlock(src, catchAt).contains("CallEndLog.startFailed("))
    }
}
