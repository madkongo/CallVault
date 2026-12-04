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
 * BabApps #519 item 4 (OP9, 2026-12-04), two log nits of the stale-recorder clear: our own older recorder was labelled "not CallVault's"
 * (the label was worked out from a command line cut at 120 characters, which cut the install directory off), and a recorder-named
 * decoy started from a path was skipped without a line.
 */
class StaleRecorderScanLogNitsTest {

    private val nul = "\u0000"
    private lateinit var proc: File
    private val killed = mutableListOf<Int>()
    private val lines = mutableListOf<String>()

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        proc = Files.createTempDirectory("proc").toFile()
    }

    @After
    fun tearDown() {
        proc.deleteRecursively()
        BoundedCall.forgetForTest()
    }

    private fun process(pid: Int, vararg argv: String, uid: Int = 2000) {
        val dir = File(proc, "$pid").apply { mkdirs() }
        File(dir, "cmdline").writeText(argv.joinToString(nul, postfix = nul))
        File(dir, "stat").writeText("$pid (x) S 1 ${"0 ".repeat(17)}4242 0")
        File(dir, "status").writeText("Name:\tx\nUmask:\t0077\nState:\tS\nUid:\t$uid\t$uid\t$uid\t$uid\nGid:\t$uid\t$uid\t$uid\t$uid\n")
    }

    private fun scan() = StaleRecorderScan(
        myPid = 100, kill = { killed += it }, log = { lines += it.render() }, warn = { lines += it.render() }, procRoot = proc,
    )

    /** The shape of a real install directory on the OP9: far longer than 120 characters in all with the class in front of it. */
    private val realApk = "/data/app/~~pNRqn9i7pWIPIZ4JZAKeAQ==/com.baba.callvault-6s89TJXKSAk32C_aPNThNw==/base.apk"

    @Test
    fun ourOwnOlderRecorderIsNotCalledNotCallVaults() {
        process(201, "app_process", "/", "com.baba.callvault.server.RecorderServer", realApk)

        scan().clear()

        assertEquals(listOf(201), killed)
        val clearing = lines.single { it.startsWith("Clearing") }
        assertTrue(clearing, clearing.contains("(CallVault's recorder)"))
        assertFalse(clearing, clearing.contains("not CallVault's"))
    }

    @Test
    fun aDecoyNamedLikeTheRecorderButStartedFromAPathIsLeftAloneAndSaid() {
        process(202, "/data/local/tmp/cvdecoy/com.baba.callvault:recorder")

        val answer = scan().clear()

        assertTrue("never killed", killed.isEmpty())
        assertEquals("v1;cleared=0;failed=0;unreadable=0;others=1", answer)
        val leaving = lines.single { it.startsWith("Leaving") }
        assertTrue(leaving, leaving.contains("started from a path"))
        assertFalse("the path itself is never printed", leaving.contains("cvdecoy") || leaving.contains("/data/local"))
    }

    @Test
    fun theRealRecorderNameIsStillOursAndAPathNamedOneIsNotACandidateToKill() {
        process(203, "com.baba.callvault:recorder")
        process(204, "/data/local/tmp/x/com.baba.callvault:recorder")

        scan().clear()

        assertEquals(listOf(203), killed)
    }

    @Test
    fun theCandidateRuleSeesAPathNamedRecorder() {
        assertTrue(StaleRecorderScan.isRecorderCandidate("/data/local/tmp/cvdecoy/com.baba.callvault:recorder$nul"))
        assertFalse(StaleRecorderScan.isRecorderCandidate("/system/bin/sh$nul"))
        assertFalse(StaleRecorderScan.isRecorderCandidate("/data/x/com.example.app:recorder$nul"))
    }
}
