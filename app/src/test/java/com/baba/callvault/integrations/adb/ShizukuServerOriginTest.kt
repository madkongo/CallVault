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

    private fun text(t: String) = ShizukuServerOrigin.ShellAnswer.Text(t)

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
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_END_MARKER), ShizukuServerOrigin.parse(out("hit:$real"), listOf(real)))
    }

    @Test
    fun `no output at all is unknown, said as empty output`() {
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.EMPTY_OUTPUT), ShizukuServerOrigin.parse(null, listOf(real)))
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.EMPTY_OUTPUT), ShizukuServerOrigin.parse("", listOf(real)))
    }

    @Test
    fun `output with no end marker is a cut-off read, not an empty one`() {
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_END_MARKER), ShizukuServerOrigin.parse("sh: syntax error\n", listOf(real)))
    }

    @Test
    fun `an unreadable environ is unknown even beside a hit`() {
        assertEquals(
            ShizukuOrigin.Unknown(OriginWhy.UNREADABLE),
            ShizukuServerOrigin.parse(out("noenv", "hit:$real", "end"), listOf(real)),
        )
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
        val origin = ShizukuServerOrigin.read(emptyList()) { ran = true; text("end\n") }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES), origin)
        assertFalse(ran)
    }

    @Test
    fun `a dir that is not safe inside single quotes is never given to the shell`() {
        var seen: String? = null
        val origin = ShizukuServerOrigin.read(listOf("/data/app/x'; rm -rf /; '", "relative/dir", real)) { seen = it; text(out("end")) }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), origin)
        assertTrue(seen!!.contains("'$real'"))
        assertFalse(seen!!.contains("rm -rf"))
        assertFalse(seen!!.contains("relative/dir"))
    }

    @Test
    fun `only unsafe dirs left means no candidates`() {
        var ran = false
        val origin = ShizukuServerOrigin.read(listOf("/x'y")) { ran = true; ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.EMPTY_OUTPUT) }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES), origin)
        assertFalse(ran)
    }

    @Test
    fun `a shell that fails says its typed reason, never a bare no-answer`() {
        for (why in listOf(OriginWhy.SHELL_OPEN_FAILED, OriginWhy.TIMED_OUT, OriginWhy.BUSY, OriginWhy.EMPTY_OUTPUT)) {
            assertEquals(ShizukuOrigin.Unknown(why), ShizukuServerOrigin.read(listOf(real)) { ShizukuServerOrigin.ShellAnswer.Failed(why) })
        }
    }

    @Test
    fun `a shell runner that throws is unknown, never proven`() {
        val o = ShizukuServerOrigin.read(listOf(real)) { throw IllegalStateException("x") } as ShizukuOrigin.Unknown
        assertEquals(OriginWhy.NO_ANSWER, o.why)
        assertEquals(IllegalStateException::class.java, o.cause?.javaClass)
    }

    // ---- the command, run by a real sh over a fake /proc -----------------------------------------------------------

    /** [uids]: the `Uid:` a pid's status shows; a pid not listed is the shell's own 2000, like an adb-started server. No entry for -1: no status file. */
    private fun fakeProc(vararg environs: Pair<String, ByteArray?>, uids: Map<String, Int> = emptyMap()): File {
        val root = tmp.newFolder("proc")
        for ((pid, bytes) in environs) {
            val dir = File(root, pid).apply { mkdirs() }
            val uid = uids[pid] ?: 2000
            if (uid >= 0) File(dir, "status").writeText("Name:\tshizuku_server\nUmask:\t0077\nUid:\t$uid\t$uid\t$uid\t$uid\nGid:\t$uid\t$uid\t$uid\t$uid\n")
            val f = File(dir, "environ")
            if (bytes != null) f.writeBytes(bytes) else { f.writeBytes("secret".toByteArray()); f.setReadable(false, false) }
        }
        return root
    }

    private fun env(vararg kv: String): ByteArray = kv.joinToString("\u0000", postfix = "\u0000").toByteArray()

    /** What `pidof shizuku_server` answers in these tests (the pids of the live server(s)). */
    private var pidSource = "echo 200"

    private fun runCommand(dirs: List<String>, proc: File): String {
        val p = ProcessBuilder("sh", "-c", ShizukuServerOrigin.command(dirs, proc.path, pidSource)).redirectErrorStream(false).start()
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
    fun `only the server pid's environ is read, not any other shell process that holds the dir`() {
        // A client app's Shizuku UserService runs as shell with CLASSPATH=<its own apk>: it must not prove its own dir.
        val clientDir = "/data/app/~~Cl==/com.client.app-Ie=="
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real/base.apk"), "250" to env("CLASSPATH=$clientDir/base.apk"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real, clientDir), proc)
        assertEquals(ShizukuOrigin.Proven(real), ShizukuServerOrigin.parse(text, listOf(real, clientDir)))
    }

    @Test
    fun `a client service's dir is not proven when only it holds the dir`() {
        val clientDir = "/data/app/~~Cl==/com.client.app-Ie=="
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real/base.apk"), "250" to env("CLASSPATH=$clientDir/base.apk"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(clientDir), proc)
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(text, listOf(clientDir)))
    }

    @Test
    fun `no server pid found is unknown, so nothing starts`() {
        pidSource = "true"
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real/base.apk"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real), proc)
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_SERVER_PID), ShizukuServerOrigin.parse(text, listOf(real)))
    }

    @Test
    fun `the value must start with the dir, a variable name that ends in CLASSPATH does not count`() {
        val proc = fakeProc("100" to null, "200" to env("BOOTCLASSPATH=$real/x.jar", "SYSTEMSERVERCLASSPATH=$real/y.jar"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real), proc)
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(text, listOf(real)))
    }

    @Test
    fun `a dir with shell pattern characters is matched literally`() {
        val odd = "/data/app/~~A*==/pkg.x?-B[1]=="
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$odd/base.apk"))
        assumeUnreadableFilesExist(proc)
        assertEquals(ShizukuOrigin.Proven(odd), ShizukuServerOrigin.parse(runCommand(listOf(odd), proc), listOf(odd)))
        val other = "/data/app/~~Axx==/pkg.xy-B1=="
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(runCommand(listOf(other), proc), listOf(other)))
    }

    @Test
    fun `the command prints with printf and never echo`() {
        val c = ShizukuServerOrigin.command(listOf(real))
        assertTrue(c, c.contains("printf") && !c.contains("echo"))
        assertTrue(c.contains("pidof shizuku_server"))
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
        pidSource = "echo 200 300"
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
        assertTrue(ShizukuServerOrigin.command(listOf(real)).contains("/proc/\$pid/environ"))
    }

    @Test
    fun `the read is capped at four seconds, off the call path`() {
        assertEquals(4_000L, ShizukuServerOrigin.READ_CAP_MS)
    }

    @Test
    fun `a pid whose environ the shell cannot open is said as unreadable, and proves nothing`() {
        val proc = fakeProc("200" to null)
        assumeUnreadableFilesExist200(proc)
        val text = runCommand(listOf(real), proc)
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.UNREADABLE), ShizukuServerOrigin.parse(text, listOf(real)))
    }

    private fun assumeUnreadableFilesExist200(proc: File) = assumeTrue(File(proc, "200/environ").let { !it.canRead() })

    @Test
    fun `an environ line that spells a marker cannot forge one`() {
        // The markers are printed only by the script itself; a server's own environment can never write a hit or an end.
        val proc = fakeProc("100" to null, "200" to env("hit:$real", "noenv", "end", "nopid"))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real), proc)
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuServerOrigin.parse(text, listOf(real)))
    }

    // ---- the decoy: an app that names its own process shizuku_server (r2 security LOW) --------------------------------------

    @Test
    fun `a decoy process named shizuku_server under an app uid does not block the real server's proof`() {
        pidSource = "echo 250 200"
        val proc = fakeProc("100" to null, "250" to null, "200" to env("CLASSPATH=$real/base.apk"), uids = mapOf("250" to 10123))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real, decoy), proc)
        assertEquals(ShizukuOrigin.Proven(real), ShizukuServerOrigin.parse(text, listOf(real, decoy)))
    }

    @Test
    fun `a decoy with a readable environ naming another dir cannot make the proof ambiguous`() {
        pidSource = "echo 250 200"
        val proc = fakeProc("100" to null, "250" to env("CLASSPATH=$decoy/base.apk"), "200" to env("CLASSPATH=$real/base.apk"), uids = mapOf("250" to 10123))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real, decoy), proc)
        assertEquals(ShizukuOrigin.Proven(real), ShizukuServerOrigin.parse(text, listOf(real, decoy)))
    }

    @Test
    fun `only a decoy running means no server pid, so nothing starts`() {
        pidSource = "echo 250"
        val proc = fakeProc("100" to null, "250" to env("CLASSPATH=$decoy/base.apk"), uids = mapOf("250" to 10123))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(decoy), proc)
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_SERVER_PID), ShizukuServerOrigin.parse(text, listOf(decoy)))
    }

    @Test
    fun `a pid whose status cannot be read is skipped, never trusted`() {
        pidSource = "echo 200"
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real/base.apk"), uids = mapOf("200" to -1))
        assumeUnreadableFilesExist(proc)
        val text = runCommand(listOf(real), proc)
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.NO_SERVER_PID), ShizukuServerOrigin.parse(text, listOf(real)))
    }

    @Test
    fun `a root server is accepted as a pid too`() {
        pidSource = "echo 200"
        val proc = fakeProc("100" to null, "200" to env("CLASSPATH=$real/base.apk"), uids = mapOf("200" to 0))
        assumeUnreadableFilesExist(proc)
        assertEquals(ShizukuOrigin.Proven(real), ShizukuServerOrigin.parse(runCommand(listOf(real), proc), listOf(real)))
    }
}
