/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.LaunchSelfCheck.Result
import com.baba.callvault.server.LaunchSelfCheck.Token as T
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** W3-G06 §5.3 (b) (#277): the self-check's verdict, its token shape, its once-per-APK gate and its source shape. */
class LaunchSelfCheckTest {
    @Before fun before() = LaunchSelfCheck.forgetForTest()
    @After fun after() = LaunchSelfCheck.forgetForTest()

    @Test
    fun `the marker means ok, even when the read was cut after it`() {
        assertEquals(Result.OK, LaunchSelfCheck.classify("cv-selfcheck ok api=34\n", timedOut = false).result)
        assertEquals(Result.OK, LaunchSelfCheck.classify("cv-selfcheck ok api=34\n", timedOut = true).result)
    }

    @Test
    fun `a missing class is told as such`() {
        val v = LaunchSelfCheck.classify("Exception in thread main java.lang.ClassNotFoundException: Didn't find class", timedOut = false)
        assertEquals(Result.CLASS_NOT_FOUND, v.result)
        assertEquals(Result.CLASS_NOT_FOUND, LaunchSelfCheck.classify("java.lang.NoClassDefFoundError: x", timedOut = false).result)
    }

    @Test
    fun `nothing printed is no output, nothing in time is timed out, and neither is an ok`() {
        assertEquals(Result.NO_OUTPUT, LaunchSelfCheck.classify("", timedOut = false).result)
        assertEquals(Result.NO_OUTPUT, LaunchSelfCheck.classify(null, timedOut = false).result)
        assertEquals(Result.TIMED_OUT, LaunchSelfCheck.classify("", timedOut = true).result)
        assertEquals(Result.TIMED_OUT, LaunchSelfCheck.classify("loading", timedOut = true).result)
    }

    @Test
    fun `anything else keeps a token shape with known words, masked numbers and paths`() {
        val v = LaunchSelfCheck.classify("java.lang.SecurityException: permission denied for pid 4242 at /data/local/tmp/secret.dex avc: foo", timedOut = false)
        assertEquals(Result.UNRECOGNISED_OUTPUT, v.result)
        assertEquals(
            listOf(T.CLASS_JAVA, T.WORD, T.DENIED, T.WORD, T.WORD, T.NUMBER, T.WORD, T.PATH, T.AVC, T.WORD),
            v.shape,
        )
        val said = LaunchSelfCheck.line(v).render()
        assertFalse("no digit run reaches the line", said.any { it.isDigit() })
        assertFalse("no path reaches the line", said.contains("secret") || said.contains("/data"))
    }

    @Test
    fun `a class name with digits keeps its letters and masks the digit run`() {
        assertEquals(listOf(T.CLASS_ANDROID), LaunchSelfCheck.shape("android.os.Foo123Bar"))
        assertEquals(listOf(T.NUMBER), LaunchSelfCheck.shape("foo123"))
    }

    @Test
    fun `the shape holds at most twelve words and reads at most 4 KB`() {
        val many = (1..40).joinToString(" ") { "word$it" }
        assertEquals(12, LaunchSelfCheck.shape(many).size)
        val long = "a ".repeat(LaunchSelfCheck.SHAPE_BYTES / 4) + "x".repeat(LaunchSelfCheck.SHAPE_BYTES) + " java.lang.Error"
        assertTrue("the cap holds the twelve words", LaunchSelfCheck.shape(long).size <= 12)
        val past = "a".repeat(LaunchSelfCheck.SHAPE_BYTES) + " java.lang.Boom"
        assertEquals("a word past the 4 KB cap is never read", listOf(T.WORD), LaunchSelfCheck.shape(past))
    }

    @Test
    fun `a path stays due after a check that did not run, for one more attempt only`() {
        val a = "/data/app/a/base.apk"
        assertTrue(LaunchSelfCheck.isDue(a))
        assertTrue(LaunchSelfCheck.beginAttempt(a))
        assertTrue("one check that did not run leaves the path free", LaunchSelfCheck.isDue(a))
        assertTrue(LaunchSelfCheck.beginAttempt(a))
        assertFalse("a second one that did not run ends it for this process", LaunchSelfCheck.isDue(a))
        assertFalse(LaunchSelfCheck.beginAttempt(a))
    }

    @Test
    fun `a verdict ends the path at once, and another APK path is another path`() {
        val a = "/data/app/a/base.apk"
        LaunchSelfCheck.beginAttempt(a)
        LaunchSelfCheck.noteVerdict(a)
        assertFalse(LaunchSelfCheck.isDue(a))
        assertFalse(LaunchSelfCheck.beginAttempt(a))
        assertTrue(LaunchSelfCheck.isDue("/data/app/b/base.apk"))
    }

    @Test
    fun `the command is the launch command's class with only the self-check argument, and no secret`() {
        val c = LaunchSelfCheck.command("/data/app/a/base.apk")
        assertEquals("CLASSPATH=/data/app/a/base.apk app_process / com.baba.callvault.server.RecorderServer --selfcheck", c)
    }

    @Test
    fun `the shaper uses no regular expression`() {
        val src = File("src/main/java/com/baba/callvault/server/LaunchSelfCheck.kt").takeIf { it.exists() }
            ?: File("app/src/main/java/com/baba/callvault/server/LaunchSelfCheck.kt")
        val code = src.readLines().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }.joinToString("\n")
        assertFalse(code.contains("Regex("))
        assertFalse(code.contains("Pattern.compile"))
        assertFalse(code.contains(".toRegex"))
    }

    @Test
    fun `the process filter does not take a self-check for a host`() {
        assertEquals(RecorderProcessFilter.Class.NOT_OURS, RecorderProcessFilter.classify("app_process\u0000/\u0000com.baba.callvault.server.RecorderServer\u0000--selfcheck", "com.baba.callvault"))
    }
}
