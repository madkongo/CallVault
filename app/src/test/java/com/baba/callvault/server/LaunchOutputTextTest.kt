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
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Random

/**
 * BabApps #484 SJ2 round 3 (review R2-1): the launch output is our own recorder's text. The samples are built from the producers: the
 * println of RecorderServer.main (same format string) and a real stack trace printed by the JVM.
 */
class LaunchOutputTextTest {

    private fun read(text: String, chunk: Int = 256): List<String> {
        val reader = LaunchOutputReader()
        val bytes = text.toByteArray()
        val out = ArrayList<String>()
        var at = 0
        while (at < bytes.size) {
            val n = minOf(chunk, bytes.size - at)
            reader.feed(bytes.copyOfRange(at, at + n), n).forEach { out += it.render() }
            at += n
        }
        reader.finish().forEach { out += it.render() }
        return out
    }

    /** The format of RecorderServer.main's println. */
    private fun startingLine(pid: Int, uid: Int, args: Array<String>) = "RecorderServer starting pid=$pid uid=$uid args=${args.joinToString(",")}"

    private fun trace(t: Throwable): String = StringWriter().also { t.printStackTrace(PrintWriter(it)) }.toString()

    @Test
    fun `the starting line is typed, and the arguments are counted, never printed`() {
        val apk = "/data/app/~~SecretDir==/com.baba.callvault-Zz==/base.apk"
        val lines = read(startingLine(4321, 2000, arrayOf(apk, "com.baba.callvault.recorder", "nonce-0501234567")) + "\n")
        assertEquals(listOf("[launch] the recorder started: pid=4321 uid=2000 launch arguments: 3"), lines)
    }

    @Test
    fun `no arguments reads zero, and the line survives being split across chunks`() {
        assertEquals(listOf("[launch] the recorder started: pid=7 uid=2000 launch arguments: 0"), read(startingLine(7, 2000, emptyArray()) + "\n", chunk = 5))
    }

    @Test
    fun `a stack trace is the class, our frames with their line, and a count of the others`() {
        val secret = "open failed: /storage/emulated/0/Recordings/0501234567.ogg"
        val failure = IllegalStateException("could not start $secret", java.io.IOException(secret))
        val lines = read(trace(failure))
        assertEquals("[launch] the recorder threw IllegalStateException", lines.first())
        assertTrue(lines.toString(), lines.any { it.startsWith("[launch]   at LaunchOutputTextTest:") })
        assertTrue(lines.toString(), lines.any { it.startsWith("[launch] caused by IOException") })
        assertTrue(lines.toString(), lines.any { it.matches(Regex("""\[launch]   \d+ stack frames outside our code""")) })
        val all = lines.joinToString("\n")
        assertFalse(all, all.contains("0501234567") || all.contains("/storage") || all.contains("org.junit") || all.contains("could not start"))
        assertFalse(all, all.contains("other line"))
    }

    @Test
    fun `an exception thread header names the class and drops the message`() {
        val lines = read("Exception in thread \"main\" java.lang.NullPointerException: Attempt to read from /sdcard/0501234567\n")
        assertEquals(listOf("[launch] the recorder threw NullPointerException"), lines)
    }

    @Test
    fun `a class outside the table reads unrecognised and counted, with no name`() {
        val lines = read("Exception in thread \"main\" com.vendor.SecretVendorException: boom 0501234567\n")
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("[launch] the recorder threw unrecognised"))
        assertFalse(lines[0], lines[0].contains("Vendor") || lines[0].contains("0501234567"))
    }

    @Test
    fun `a line that matches nothing is one numbered skeleton, and it holds no path or number`() {
        val lines = read("app_process: /data/app/~~SecretDir==/com.baba.callvault-Zz==/base.apk 0501234567\nsh: 1: foo: not found\n")
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].startsWith("[launch] other line 1: "))
        assertTrue(lines[1], lines[1].startsWith("[launch] other line 2: "))
        assertFalse(lines[0], lines[0].contains("SecretDir") || lines[0].contains("0501234567"))
    }

    @Test
    fun `the starting line that prints only the argument count is typed with that count`() {
        assertEquals(listOf("[launch] the recorder started: pid=7 uid=2000 launch arguments: 3"), read("RecorderServer starting pid=7 uid=2000 args=3\n"))
    }

    @Test
    fun `a look-alike starting line with a bad pid is not typed`() {
        val lines = read("RecorderServer starting pid=abc uid=2000 args=/data/x\n")
        assertTrue(lines[0], lines[0].startsWith("[launch] other line 1: "))
    }

    @Test
    fun `64 KB of garbage ends quickly and logs a bounded number of short lines`() {
        val rnd = Random(484)
        val garbage = String(CharArray(64 * 1024) { (32 + rnd.nextInt(95)).toChar() })
        val pathological = "RecorderServer starting pid=" + "1".repeat(64 * 1024) + "\n" + "Caused by: " + "a.".repeat(32 * 1024) + "\n" +
            "\tat " + "com.baba.callvault.".repeat(3000) + "(" + "x".repeat(4000) + ")\n" + "a:".repeat(32 * 1024)
        for (text in listOf(garbage, garbage.replace(' ', '\n'), pathological)) {
            val start = System.nanoTime()
            val lines = read(text, chunk = 256)
            assertTrue("took too long", (System.nanoTime() - start) < 5_000_000_000L)
            assertTrue(lines.size <= 202)
            val longest = lines.maxOf { it.length }
            assertTrue("longest line $longest", longest < 1_500)
        }
    }
}
