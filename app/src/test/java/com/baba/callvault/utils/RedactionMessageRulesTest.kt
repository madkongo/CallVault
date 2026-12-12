/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #518 round 2: no blanket cut of exception messages. After a throwable's separator a CURRENT line keeps its message and loses
 * only quoted spans and `{…}` dumps; a line from an older redactor (strict) loses the message. Golden before/after cases from real
 * current lines, and the same cleaning on every line of a multi-line entry.
 */
class RedactionMessageRulesTest {

    private fun clean(text: String, strict: Boolean = false) = Redaction.clean(text, Redaction.Target.EXPORT, "salt", strict = strict)

    @Test
    fun aFileNotFoundKeepsItsErrno() {
        val line = "Caused by: java.io.FileNotFoundException: /storage/emulated/0/Calls/Sara Cohen.ogg: open failed: ENOENT (No such file or directory)"
        val out = clean(line)
        assertTrue(out, out.contains("ENOENT (No such file or directory)"))
        assertFalse(out, out.contains("Sara"))
    }

    @Test
    fun aFailureChainLineKeepsItsCausesAndOutcome() {
        val line = "Approving this Wi-Fi for Wireless debugging threw InvocationTargetException, caused by SecurityException: not allowed to approve 'Cohen Family WiFi'; answering FAILED"
        val out = clean(line)
        assertTrue(out, out.contains("caused by SecurityException: not allowed to approve"))
        assertTrue(out, out.endsWith("; answering FAILED"))
        assertFalse(out, out.contains("Cohen"))
    }

    @Test
    fun theTranscriptNotifierLineStaysIntact() {
        val line = "Could not name the recording for the notification (SecurityException: Permission Denial: opening provider from pid 4242); using its file label"
        assertEquals(line, clean(line))
    }

    @Test
    fun anIntentDumpAfterAThrowableIsCutAndTheRestStays() {
        val out = clean("startActivity threw ActivityNotFoundException: No Activity found to handle Intent { act=android.intent.action.VIEW dat=content://x/Sara } on this phone")
        assertFalse(out, out.contains("Sara") || out.contains("act="))
        assertTrue(out, out.contains("No Activity found to handle Intent [text] on this phone"))
    }

    @Test
    fun anApostropheInAWordIsNotAQuote() {
        val line = "Failed: IllegalStateException: can't open the player, it's busy"
        assertEquals(line, clean(line))
    }

    @Test
    fun aLogKeyEndingInErrorIsNotAClassName() {
        val line = "lastError: no route to host ok=false"
        assertEquals(line, clean(line, strict = true))
    }

    @Test
    fun strictCutsTheMessageAndAnyQuotedSpanOnTheLine() {
        assertEquals("x threw IllegalStateException: [message]", clean("x threw IllegalStateException: no contact named Sara Cohen", strict = true))
        val quoted = clean("could not find 'Sara Cohen' in the list", strict = true)
        assertEquals("could not find [text] in the list", quoted)
    }

    @Test
    fun aContinuationLineIsCleanedAsItsFirstLineIs() {
        val entry = "x threw SQLiteException: near \"x\": syntax error\n  while compiling: SELECT display_name='Sara Cohen' FROM t\n\tat a.b.C.d(C.java:1)\nplain line after"
        val current = clean(entry).split("\n")
        assertFalse(current.toString(), current[1].contains("Sara"))
        assertTrue(current.toString(), current[1].contains("while compiling"))
        assertEquals("\tat a.b.C.d(C.java:1)", current[2])
        assertEquals("plain line after", current[3])
        val strict = clean(entry, strict = true).split("\n")
        assertEquals("  [message]", strict[1])
        assertEquals("\tat a.b.C.d(C.java:1)", strict[2])
        assertEquals("plain line after", strict[3])
    }

    @Test
    fun aLineWithNoMessageBeforeItIsNotACutContinuation() {
        val entry = "first line\nsecond with 'quote' text"
        assertEquals(entry, clean(entry))
    }

    @Test
    fun loopbackPortsGoOnlyFromStrictLinesAndInEveryForm() {
        listOf("127.0.0.1:39917", "localhost:39917", "[::1]:39917", "[::]:39917", "0.0.0.0:39917").forEach {
            assertFalse(it, clean("Trying $it now", strict = true).contains("39917"))
            assertTrue(it, clean("Trying $it now", strict = false).contains("39917"))
        }
    }

    @Test
    fun stagingAndExpandApkPathsAreCut() {
        val out = clean("apk=/data/app-staging/vmdl123.tmp/base.apk and /mnt/expand/1234-abcd/app/~~x==/com.example-y==/base.apk end")
        assertFalse(out, out.contains("vmdl123") || out.contains("1234-abcd") || out.contains("com.example"))
    }

    @Test
    fun cleaningIsIdempotentInBothModes() {
        val line = "x threw IllegalStateException: no 'Sara' {a=b} in /data/app/~~x==/p-y==/base.apk 127.0.0.1:5555"
        listOf(true, false).forEach { strict -> clean(line, strict).let { assertEquals(it, clean(it, strict)) } }
    }
}
