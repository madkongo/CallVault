/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * G06-A (BabApps #436, #214, r1 L1): the recorder clears other CallVault recorders by walking /proc in its own process,
 * bounded, with no forked pgrep. A fake /proc tree stands in for the kernel's.
 */
class StaleRecorderScanTest {

    private val nul = "\u0000"
    private lateinit var proc: File
    private val killed = mutableListOf<Int>()
    private val lines = mutableListOf<String>()

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        proc = Files.createTempDirectory("proc").toFile()
        File(proc, "self").mkdirs() // not a pid: ignored
    }

    @After
    fun tearDown() {
        proc.deleteRecursively()
        BoundedCall.forgetForTest()
    }

    private fun process(pid: Int, vararg argv: String, ppid: Int = 1, start: Long = 4242, uid: Int = 2000) {
        val dir = File(proc, "$pid").apply { mkdirs() }
        File(dir, "cmdline").writeText(argv.joinToString(nul, postfix = nul))
        File(dir, "stat").writeText("$pid (x) S $ppid ${"0 ".repeat(17)}$start 0")
        File(dir, "status").writeText("Name:\tx\nUmask:\t0077\nState:\tS\nUid:\t$uid\t$uid\t$uid\t$uid\nGid:\t$uid\t$uid\t$uid\t$uid\n")
    }

    private fun scan(
        kill: (Int) -> Unit = { killed += it },
        capMs: Long = 1_500,
        betweenWalkAndKills: () -> Unit = {},
        readText: (File) -> String = { it.readText() },
    ) = StaleRecorderScan(
        myPid = 100, kill = kill, log = { lines += it.render() }, warn = { lines += it.render() }, procRoot = proc, capMs = capMs,
        betweenWalkAndKillsForTest = betweenWalkAndKills, readText = readText,
    )

    private val daemon = arrayOf("app_process", "/", "com.baba.callvault.server.RecorderServer", "/data/app/~~r4nd==/com.baba.callvault-AbC==/base.apk")

    @Test
    fun `a sibling daemon and our Shizuku recorder are cleared, never this process or another build's recorder`() {
        process(100, *daemon)
        process(201, *daemon)
        process(202, "com.baba.callvault:recorder")
        process(203, "com.baba.callvault.instrtest:recorder")
        process(300, "system_server")

        val answer = scan().clear()

        // W3-G13 §4.1: the instrumented-test build's recorder (203) is another app's: left alone and counted as "others".
        assertEquals(listOf(201, 202), killed.sorted())
        assertEquals("v1;cleared=2;failed=0;unreadable=0;others=1", answer)
    }

    @Test
    fun `the adb launcher shell that only mentions the class is left alone`() {
        process(201, "sh", "-c", "setsid sh -c 'CLASSPATH=/a/base.apk exec app_process / com.baba.callvault.server.RecorderServer /a/base.apk' >/dev/null & sleep 3")
        assertEquals("v1;cleared=0;failed=0;unreadable=0", scan().clear())
        assertTrue(killed.isEmpty())
        assertTrue(lines.toString(), lines.any { it.contains("launcher process") })
    }

    @Test
    fun `another app's recorder process is not ours and is never killed`() {
        process(201, "com.example.voicememo:recorder")
        process(202, "org.other.app:recorder")
        assertEquals("v1;cleared=0;failed=0;unreadable=0", scan().clear())
        assertTrue(killed.isEmpty())
    }

    @Test
    fun `a self-check process is not a recorder host`() {
        process(201, "app_process", "/", "com.baba.callvault.server.RecorderServer", "--selfcheck")
        assertEquals("v1;cleared=0;failed=0;unreadable=0", scan().clear())
        assertTrue(killed.isEmpty())
    }

    @Test
    fun `an unreadable entry is skipped and said once, the rest is still cleared`() {
        process(201, *daemon)
        File(proc, "202").mkdirs() // no cmdline file: the process ended mid-walk
        File(proc, "203").mkdirs()
        assertEquals("a blind walk is told apart from a clean one", "v1;cleared=1;failed=0;unreadable=2", scan().clear())
        assertEquals(listOf(201), killed)
        assertEquals(1, lines.count { it.contains("could not be read") })
        assertTrue(lines.first { it.contains("could not be read") }.contains("2 "))
    }

    @Test
    fun `a kill refused with EPERM is counted as failed, not cleared`() {
        process(201, *daemon)
        process(202, *daemon)
        val answer = scan(kill = { pid -> if (pid == 201) throw SecurityException("EPERM") else killed += pid }).clear()
        assertEquals("v1;cleared=1;failed=1;unreadable=0", answer)
        assertTrue(lines.any { it.contains("Could not kill 201") })
    }

    @Test
    fun `a walk that does not finish in time kills nothing and answers unknown`() {
        process(201, *daemon)
        // A /proc whose listing never ends stands in for a parked read.
        val parkedRoot = object : File(proc.path) {
            override fun list(): Array<String> { Thread.sleep(10_000); return super.list() }
        }
        val s = StaleRecorderScan(myPid = 100, kill = { killed += it }, log = { lines += it.render() }, warn = { lines += it.render() }, procRoot = parkedRoot, capMs = 300)
        val began = System.nanoTime()
        val answer = s.clear()
        val tookMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 2_000)
        assertTrue(answer, answer.startsWith("unknown:"))
        assertEquals(answer, s.last)
        assertTrue("UNKNOWN never kills", killed.isEmpty())
    }

    @Test
    fun `before any clear the dump says none`() {
        assertEquals("none", scan().last)
    }

    @Test
    fun `the filter excludes a self-check process and keeps the old answers`() {
        val app = "com.baba.callvault"
        assertEquals(RecorderProcessFilter.Class.NOT_OURS, RecorderProcessFilter.classify("app_process$nul/${nul}com.baba.callvault.server.RecorderServer$nul--selfcheck$nul", app))
        assertEquals(RecorderProcessFilter.Class.OURS, RecorderProcessFilter.classify("app_process$nul/${nul}com.baba.callvault.server.RecorderServer$nul/a/com.baba.callvault-x==/base.apk$nul", app))
        assertEquals(RecorderProcessFilter.Class.UNREADABLE, RecorderProcessFilter.classify(null, app))
    }

    // ---- round 2: the pid is re-verified right before each kill (never the wrong process) ----

    @Test
    fun `a pid reused by another program between the walk and the kill is not killed`() {
        process(201, *daemon)
        val answer = scan(betweenWalkAndKills = { process(201, "com.example.music", start = 9999, uid = 10123) }).clear()
        assertTrue("no kill of a reused pid", killed.isEmpty())
        assertEquals("v1;cleared=0;failed=0;unreadable=0", answer)
        assertTrue(lines.toString(), lines.any { it.contains("pid changed or unreadable") })
    }

    @Test
    fun `a pid whose start time changed (same command line) is not killed`() {
        process(201, *daemon)
        scan(betweenWalkAndKills = { process(201, *daemon, start = 5555) }).clear()
        assertTrue(killed.isEmpty())
    }

    @Test
    fun `a pid that vanished before the kill is not killed and counts as unreadable`() {
        process(201, *daemon)
        val answer = scan(betweenWalkAndKills = { File(proc, "201").deleteRecursively() }).clear()
        assertTrue(killed.isEmpty())
        assertEquals("v1;cleared=0;failed=0;unreadable=1", answer)
    }

    @Test
    fun `a matching process under an app uid is never a recorder and is not killed`() {
        process(201, *daemon, uid = 10123)
        assertEquals("v1;cleared=0;failed=0;unreadable=0", scan().clear())
        assertTrue(killed.isEmpty())
    }

    @Test
    fun `a root host is a recorder uid and is cleared`() {
        process(201, "com.baba.callvault:recorder", uid = 0)
        assertEquals("v1;cleared=1;failed=0;unreadable=0", scan().clear())
        assertEquals(listOf(201), killed)
    }

    @Test
    fun `a matched process whose uid cannot be read is skipped as unreadable`() {
        process(201, *daemon)
        File(proc, "201/status").delete()
        assertEquals("v1;cleared=0;failed=0;unreadable=1", scan().clear())
        assertTrue(killed.isEmpty())
    }

    // ---- round 3: the re-check and the kills run inside the bound ----

    @Test
    fun `a re-read that blocks before the kill is cut at the bound, and nothing is killed after it`() {
        process(201, *daemon)
        process(202, *daemon)
        val cmdlineReads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        val workerDone = java.util.concurrent.CountDownLatch(1)
        val reader: (File) -> String = { f ->
            // The walk reads 201/cmdline once; the second read is the re-check before the kill: it parks, deaf to
            // interrupts like a read on a wedged process, then answers unchanged once let go.
            if (f.path.endsWith("201/cmdline") && cmdlineReads.incrementAndGet() == 2) {
                while (release.count > 0L) try { release.await() } catch (_: InterruptedException) { }
            }
            f.readText()
        }
        val s = scan(capMs = 300, readText = reader, kill = { killed += it; workerDone.countDown() })
        val began = System.nanoTime()
        val answer = s.clear()
        val tookMs = (System.nanoTime() - began) / 1_000_000
        assertTrue("the caller's thread is free at the bound, took $tookMs ms", tookMs < 2_000)
        assertTrue(answer, answer.startsWith("unknown:timeout"))
        release.countDown()
        // The worker now wakes up with an unchanged read: it must not kill 201 or 202 after the give-up.
        assertFalse("no kill after the bound", workerDone.await(800, java.util.concurrent.TimeUnit.MILLISECONDS))
        assertTrue(killed.isEmpty())
        assertTrue(lines.toString(), lines.any { it.contains("nothing more is killed") })
    }

    @Test
    fun `kills made before the bound are still counted in the unknown answer`() {
        process(201, *daemon)
        process(202, *daemon)
        val release = java.util.concurrent.CountDownLatch(1)
        var reads202 = 0
        val reader: (File) -> String = { f ->
            if (f.path.endsWith("202/cmdline") && ++reads202 == 2) {
                while (release.count > 0L) try { release.await() } catch (_: InterruptedException) { }
            }
            f.readText()
        }
        val answer = scan(capMs = 500, readText = reader).clear()
        release.countDown()
        assertEquals("unknown:timeout;cleared=1;failed=0;unreadable=0", answer)
        assertEquals(listOf(201), killed)
    }

    @Test
    fun `entries that changed or could not be read again are told in one line per scan`() {
        process(201, *daemon)
        process(202, *daemon)
        process(203, *daemon)
        scan(betweenWalkAndKills = {
            File(proc, "201").deleteRecursively()
            File(proc, "202").deleteRecursively()
            process(203, "other", uid = 10001)
        }).clear()
        assertEquals(lines.toString(), 1, lines.count { it.contains("pid changed or unreadable") })
        assertTrue(killed.isEmpty())
    }

    // ---- W3-G13 §4.1/§4.2 (G13-D1): only OUR processes, and only OUR scrcpy servers ----

    private fun scrcpy(pid: Int, classpath: String?, uid: Int = 2000, start: Long = 4242, readable: Boolean = true) {
        process(pid, "app_process", "/", "com.genymobile.scrcpy.Server", "3.3.4", "audio=true", "video=false", "control=false", start = start, uid = uid)
        if (readable) File(proc, "$pid/environ").writeText(listOfNotNull("PATH=/system/bin", classpath?.let { "CLASSPATH=$it" }).joinToString(nul, postfix = nul))
    }

    private val ourJar = "/data/local/tmp/cv-scrcpy-3.3.4-0123456789ab.bin"

    @Test
    fun `another build's daemon and another build's recorder are left alone and counted as others`() {
        process(201, "app_process", "/", "com.baba.callvault.server.RecorderServer", "/data/app/~~r/com.baba.callvault.instrtest-x==/base.apk")
        process(202, "com.baba.callvault.instrtest:recorder")
        process(203, *daemon)
        val answer = scan().clear()
        assertEquals(listOf(203), killed)
        assertEquals("v1;cleared=1;failed=0;unreadable=0;others=2", answer)
        assertTrue(lines.toString(), lines.any { it.contains("not CallVault's own") })
    }

    @Test
    fun `a clean scan answers exactly as before with no others field`() {
        process(201, *daemon)
        assertEquals("v1;cleared=1;failed=0;unreadable=0", scan().clear())
    }

    @Test
    fun `a daemon whose install directory is another package is never killed even under our class name`() {
        process(201, "app_process", "/", "com.baba.callvault.server.RecorderServer", "/data/app/x/base.apk")
        scan().clear()
        assertTrue(killed.isEmpty())
    }

    @Test
    fun `the scan answers for the build's own application id`() {
        process(201, "app_process", "/", "com.baba.callvault.server.RecorderServer", "/data/app/~~r/com.baba.callvault.instrtest-x==/base.apk")
        process(202, "com.baba.callvault.instrtest:recorder")
        val instr = StaleRecorderScan(
            myPid = 100, kill = { killed += it }, log = { lines += it.render() }, warn = { lines += it.render() }, procRoot = proc,
            appId = "com.baba.callvault.instrtest",
        )
        instr.clear()
        assertEquals(listOf(201, 202), killed.sorted())
    }

    @Test
    fun `our scrcpy server is killed and a desktop scrcpy beside it is not`() {
        scrcpy(201, ourJar)
        scrcpy(202, "/data/local/tmp/scrcpy-server.jar")
        scrcpy(203, "/storage/emulated/0/Android/data/com.baba.callvault/files/scrcpy-3.3.4-server.jar")
        scrcpy(204, null)
        val answer = scan().clearScrcpy()
        assertEquals(listOf(201, 203), killed.sorted())
        assertEquals("v1;cleared=2;failed=0;unreadable=0;others=2", answer)
    }

    @Test
    fun `a scrcpy server whose environment cannot be read is not killed and is counted unreadable`() {
        scrcpy(201, ourJar, readable = false)
        val answer = scan().clearScrcpy()
        assertTrue(killed.isEmpty())
        assertEquals("v1;cleared=0;failed=0;unreadable=1", answer)
    }

    @Test
    fun `a scrcpy server under an app uid is never ours`() {
        scrcpy(201, ourJar, uid = 10123)
        scan().clearScrcpy()
        assertTrue(killed.isEmpty())
    }

    @Test
    fun `a scrcpy server whose classpath changed before the kill is not killed`() {
        scrcpy(201, ourJar)
        scan(betweenWalkAndKills = { scrcpy(201, "/data/local/tmp/scrcpy-server.jar") }).clearScrcpy()
        assertTrue("a reused pid with another jar is not ours", killed.isEmpty())
        assertTrue(lines.toString(), lines.any { it.contains("pid changed or unreadable") })
    }

    @Test
    fun `a scrcpy server whose environment became unreadable before the kill is not killed`() {
        scrcpy(201, ourJar)
        val answer = scan(betweenWalkAndKills = { File(proc, "201/environ").delete() }).clearScrcpy()
        assertTrue(killed.isEmpty())
        assertEquals("v1;cleared=0;failed=0;unreadable=1", answer)
    }

    @Test
    fun `the host clear leaves a live scrcpy server of ours alone and only the scrcpy clear ends it`() {
        process(201, *daemon)
        scrcpy(202, ourJar, start = 5555)
        val answer = scan().clear()
        assertEquals("a mid-call scrcpy child of this host must survive a bring-up clear", listOf(201), killed)
        assertEquals("v1;cleared=1;failed=0;unreadable=0", answer)
        assertTrue(lines.toString(), lines.none { it.contains("scrcpy") && it.contains("202") })
    }

    @Test
    fun `the scrcpy-only clear ends our servers and leaves recorder hosts and the dump alone`() {
        process(201, *daemon)
        scrcpy(202, ourJar)
        val s = scan()
        s.clearScrcpy()
        assertEquals(listOf(202), killed)
        assertEquals("none", s.last)
    }

    @Test
    fun `a scrcpy clear that cannot finish in time kills nothing more and answers unknown`() {
        scrcpy(201, ourJar)
        val release = java.util.concurrent.CountDownLatch(1)
        val reader: (File) -> String = { f ->
            if (f.path.endsWith("201/environ")) while (release.count > 0L) try { release.await() } catch (_: InterruptedException) { }
            f.readText()
        }
        val answer = scan(capMs = 300, readText = reader).clearScrcpy()
        release.countDown()
        assertTrue(answer, answer.startsWith("unknown:timeout"))
        assertTrue(killed.isEmpty())
    }
}

/** G04-D2 L3: the stay rule's scan is read-only: it counts other hosts and never kills. */
class StaleRecorderScanReadOnlyTest {
    private val nul = "\u0000"
    private val daemon = arrayOf("app_process", "/", "com.baba.callvault.server.RecorderServer", "/data/app/~~r4nd==/com.baba.callvault-AbC==/base.apk")

    private fun proc(vararg pids: Int): File {
        val root = Files.createTempDirectory("proc").toFile()
        for (pid in pids) {
            val dir = File(root, "$pid").apply { mkdirs() }
            File(dir, "cmdline").writeText(daemon.joinToString(nul, postfix = nul))
            File(dir, "stat").writeText("$pid (x) S 1 ${"0 ".repeat(17)}4242 0")
            File(dir, "status").writeText("Name:\tx\nUid:\t2000\t2000\t2000\t2000\n")
        }
        return root
    }

    @Test fun `it counts other hosts, excludes itself and never kills`() {
        BoundedCall.forgetForTest()
        val root = proc(100, 201, 202)
        val killed = mutableListOf<Int>()
        val scan = StaleRecorderScan(myPid = 100, kill = { killed += it }, log = {}, warn = {}, procRoot = root)
        assertEquals(2, scan.otherHostCountOrNull())
        assertEquals("nothing killed", emptyList<Int>(), killed)
        assertEquals("last is untouched", "none", scan.last)
        root.deleteRecursively()
    }

    @Test fun `no other host is zero, an unlistable proc is unknown`() {
        BoundedCall.forgetForTest()
        val root = proc(100)
        assertEquals(0, StaleRecorderScan(myPid = 100, kill = {}, log = {}, warn = {}, procRoot = root).otherHostCountOrNull())
        root.deleteRecursively()
        assertEquals(null, StaleRecorderScan(myPid = 100, kill = {}, log = {}, warn = {}, procRoot = File(root, "gone")).otherHostCountOrNull())
    }
}
