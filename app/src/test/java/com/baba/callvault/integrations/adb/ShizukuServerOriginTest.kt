/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * N2-044 (W3-G13 §4.3): the proof that a running Shizuku server was started from one manager's install dir.
 * The command is run by a REAL `sh` over a fake /proc here, because the first draft of it failed on every phone: the device
 * grep exits 2 when some environ files are unreadable, so `grep -l ... && echo hit` never said hit (PIN-1a spike, 2026-12-03).
 */
class ShizukuServerOriginTest {

    @get:Rule val tmp = TemporaryFolder()

    private val real = "/data/app/~~AbC==/moe.shizuku.privileged.api-XyZ=="
    private val decoy = "/data/app/~~Q1w==/com.squat.app-Lm0=="

    private fun out(vararg lines: String) = lines.joinToString("\n", postfix = "\n")

    // ---- parse -------------------------------------------------------------------------------------------------------

    @Test
    fun `exactly one hit and the end marker is proven`() {
        assertEquals(ShizukuOrigin.Proven(real), ShizukuServerOrigin.parse(out("hit:$real", "end"), listOf(real, decoy)))
    }

    @Test
    fun `no hit with the end marker is unproven, not unknown`() {
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(out("end"), listOf(real, decoy)))
    }

    @Test
    fun `two hits are ambiguous and prove nothing`() {
        assertEquals(
            ShizukuOrigin.Unproven(OriginWhy.AMBIGUOUS),
            ShizukuServerOrigin.parse(out("hit:$real", "hit:$decoy", "end"), listOf(real, decoy)),
        )
    }

    @Test
    fun `a hit with no end marker is unknown (a cut-off read)`() {
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), ShizukuServerOrigin.parse(out("hit:$real"), listOf(real)))
    }

    @Test
    fun `no output at all is unknown`() {
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), ShizukuServerOrigin.parse(null, listOf(real)))
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), ShizukuServerOrigin.parse("", listOf(real)))
    }

    @Test
    fun `a hit line for a dir that was not asked about is ignored`() {
        // Only our own question's answers count: a stray line naming some other dir proves nothing.
        assertEquals(
            ShizukuOrigin.Unproven(OriginWhy.NO_MATCH),
            ShizukuServerOrigin.parse(out("hit:/data/app/~~zz==/evil-1==", "end"), listOf(real)),
        )
    }

    @Test
    fun `the same dir twice in the output is one hit`() {
        assertEquals(ShizukuOrigin.Proven(real), ShizukuServerOrigin.parse(out("hit:$real", "hit:$real", "end"), listOf(real)))
    }

    // ---- read ---------------------------------------------------------------------------------------------------------

    @Test
    fun `no candidate dirs is unproven and runs no shell`() {
        var ran = false
        val origin = ShizukuServerOrigin.read(emptyList()) { ran = true; "end\n" }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES), origin)
        assertFalse(ran)
    }

    @Test
    fun `a dir that is not safe inside single quotes is never given to the shell`() {
        var seen: String? = null
        val origin = ShizukuServerOrigin.read(listOf("/data/app/x'; rm -rf /; '", "relative/dir", real)) { seen = it; out("end") }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), origin)
        assertTrue(seen!!.contains("'$real'"))
        assertFalse(seen!!.contains("rm -rf"))
        assertFalse(seen!!.contains("relative/dir"))
    }

    @Test
    fun `only unsafe dirs left means no candidates`() {
        var ran = false
        val origin = ShizukuServerOrigin.read(listOf("/x'y")) { ran = true; null }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES), origin)
        assertFalse(ran)
    }

    @Test
    fun `a shell that gives no answer is unknown`() {
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), ShizukuServerOrigin.read(listOf(real)) { null })
    }

    @Test
    fun `a shell that throws is unknown, never proven`() {
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER), ShizukuServerOrigin.read(listOf(real)) { throw IllegalStateException("x") })
    }

    // ---- the command, run by a real sh over a fake /proc -----------------------------------------------------------

    private fun fakeProc(vararg environs: Pair<String, ByteArray?>): File {
        val root = tmp.newFolder("proc")
        for ((pid, bytes) in environs) {
            val dir = File(root, pid).apply { mkdirs() }
            val f = File(dir, "environ")
            if (bytes != null) f.writeBytes(bytes) else { f.writeBytes("secret".toByteArray()); f.setReadable(false, false) }
        }
        return root
    }

    private fun env(vararg kv: String): ByteArray = kv.joinToString("\u0000", postfix = "\u0000").toByteArray()

    private fun runCommand(dirs: List<String>, proc: File): String {
        val p = ProcessBuilder("sh", "-c", ShizukuServerOrigin.command(dirs, proc.path)).redirectErrorStream(false).start()
        val text = p.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue(p.waitFor(20, TimeUnit.SECONDS))
        return text
    }

    private fun assumeUnreadableFilesExist(proc: File) {
        // Running as root reads everything, which is not the situation (shell reads 364 of ~370 environ files, PIN-1a).
        assumeTrue(File(proc, "100/environ").let { !it.canRead() })
    }

    @Test
    fun `a match is found even when other environ files cannot be read (the PIN-1a exit-status failure)`() {
        val proc = fakeProc(
            "100" to null, // unreadable, sorts first
            "200" to env("PATH=/bin", "CLASSPATH=$real/base.apk"),
            "300" to env("PATH=/bin"),
            "400" to null,
        )
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real, decoy), proc)
        assertEquals(ShizukuOrigin.Proven(real), ShizukuServerOrigin.parse(text, listOf(real, decoy)))
    }

    @Test
    fun `a decoy dir with no server started from it is not a hit`() {
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real/base.apk"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(decoy), proc)
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(text, listOf(decoy)))
    }

    @Test
    fun `a dir that is only a prefix of the server's dir is not a hit`() {
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real-evil/base.apk"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real), proc)
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(text, listOf(real)))
    }

    @Test
    fun `two servers from two candidate dirs are ambiguous`() {
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real/base.apk"), "300" to env("CLASSPATH=$decoy/base.apk"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real, decoy), proc)
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.AMBIGUOUS), ShizukuServerOrigin.parse(text, listOf(real, decoy)))
    }

    @Test
    fun `a CLASSPATH that merely contains the dir later in the value is not a hit`() {
        // The match is anchored on `CLASSPATH=<dir>/`: another variable or a longer value that mentions the dir is not the server's.
        val proc = fakeProc("100" to null, "200" to env("OTHER_CLASSPATH_NOTE=x", "CLASSPATH=/system/framework/a.jar:$real/base.apk"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real), proc)
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(text, listOf(real)))
    }

    @Test
    fun `the default command reads the real proc`() {
        assertTrue(ShizukuServerOrigin.command(listOf(real)).contains("/proc/[0-9]*/environ"))
    }

    @Test
    fun `the read is capped at one and a half seconds`() {
        assertEquals(1_500L, ShizukuServerOrigin.READ_CAP_MS)
    }
}
