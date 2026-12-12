/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.ShizukuBackend
import io.github.muntashirakon.adb.AdbInputStream
import io.github.muntashirakon.adb.AdbStream
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G13-D2 fix: on EVERY path that restarts adbd, the origin of the running Shizuku server is sampled BEFORE the restart command, and the
 * heal gets the proven origin by value. Three callers restart adbd: the USB-config change, the off-Wi-Fi arm and the disarm.
 * The USB path runs for real below; the arm and the disarm are private to a lock-and-connection flow, so their wiring is read from
 * the source with the restart commands located by brace matching (never a fixed character window).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AdbdChurnSampleWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val proven = ShizukuOrigin.Proven("/data/app/~~A==/moe.shizuku.privileged.api-B==")
    private val events = mutableListOf<String>()
    private val healOrigin = slot<ShizukuOrigin>()

    @Before
    fun setUp() {
        WirelessDebuggingLease.reset()
        mockkObject(AdbShell, ShizukuBackend, ShizukuOriginSample, ShizukuRestarter)
        every { ShizukuBackend.isRunning() } returns true
        every { ShizukuOriginSample.forContext(any()) } answers { events += "sample"; proven }
        every { ShizukuRestarter.healAfterAdbdRestart(any(), any(), any(), capture(healOrigin)) } answers { events += "heal" }
        every { AdbShell.ensureConnected(any()) } answers { events += "connect"; true }
        every { AdbShell.releaseWirelessDebugging(any(), any(), any(), any()) } returns Unit
        every { AdbShell.openShell(any(), any()) } answers {
            events += "shell:" + secondArg<String>().substringBefore(' ')
            val eof = mockk<AdbInputStream>(relaxed = true) {
                every { read() } returns -1
                every { read(any<ByteArray>(), any(), any()) } returns -1
                every { read(any<ByteArray>()) } returns -1
            }
            mockk<AdbStream>(relaxed = true) { every { openInputStream() } returns eof }
        }
    }

    @After
    fun tearDown() {
        WirelessDebuggingLease.reset()
        unmockkAll()
    }

    @Test
    fun `the USB-config change samples the origin after it connects and before the svc restart, then heals from the proven origin`() {
        UsbDefaultConfig.setViaShell(app, UsbDefaultMode.CHARGING)

        val sample = events.indexOf("sample")
        val restart = events.indexOf("shell:svc")
        assertTrue("no sample: $events", sample >= 0)
        assertTrue("no svc restart: $events", restart >= 0)
        assertTrue("the connect must come first so the read has a connection: $events", events.indexOf("connect") < sample)
        assertTrue("the sample must come BEFORE the restart: $events", sample < restart)
        assertTrue("the heal must come after the restart: $events", restart < events.indexOf("heal"))
        assertEquals(proven, healOrigin.captured)
    }

    // ---- the arm and the disarm: every restart command sits inside an `around` block, and nothing restarts before it --------------

    private val shellSource: String by lazy {
        val dir = listOf(File("."), File("app")).first { File(it, "src/main/java").isDirectory }
        val raw = File(dir, "src/main/java/com/baba/callvault/integrations/adb/AdbShell.kt").readText()
        stripComments(raw)
    }

    @Test
    fun `the off-Wi-Fi arm and the disarm restart adbd only inside an around block`() {
        val blocks = aroundBlocks(shellSource)
        // Round 2 of rf/g04-e2: the pairing refresh's own `tcpip:` and `usb:` (pairingFireTcpip, pairingCloseUsb) are two more callers, each
        // inside its own around block, so four in all. They restart through fireStream, which the restart-site scan below now matches too.
        assertEquals("the arm, the disarm and the two pairing-refresh restarts each call around once: $blocks", 4, blocks.size)
        val restartSites = Regex("""(?<!fun )armFireThread\(mgr|(?<!fun )fireStream\(mgr|openStream\("usb:"\)|openStream\("tcpip:""").findAll(shellSource).map { it.range.first }.toList()
        assertTrue("restart sites were not found, is the source still read? $restartSites", restartSites.size >= 3)
        for (site in restartSites) {
            val owner = blocks.firstOrNull { site in it }
            // the one place that opens `tcpip:` is armFireThread's own body, which the arm block calls.
            assertTrue("a restart command outside an around block at $site", owner != null || insideArmFireThread(site))
        }
        // The arm's block calls the fire thread, the disarm's block opens `usb:`.
        assertTrue(blocks.any { shellSource.substring(it).contains("armFireThread(mgr") })
        assertTrue(blocks.any { shellSource.substring(it).contains("openStream(\"usb:\")") })
    }

    @Test
    fun `the arm and the disarm ask the veto again after the sample, never before it only`() {
        // `around` asks `recheck` after the sample (AdbdChurnNoticeOriginTest); here: both callers pass the caller's own veto as recheck.
        val calls = Regex("""AdbdChurnNotice\.around\(""").findAll(shellSource).map { it.range.last }.toList()
        assertEquals(4, calls.size)
        for (open in calls) {
            val argsEnd = matching(shellSource, open, '(', ')')
            val args = shellSource.substring(open, argsEnd)
            // The pairing refresh passes its own call veto (`stop`), which also reads the call state, as the recheck.
            assertTrue(args.contains("recheck = mayProceed") || args.contains("recheck = { if (stop()) CallBlock.CALL_UP else null }"))
        }
    }

    private fun insideArmFireThread(site: Int): Boolean {
        // Since the pairing refresh shares fireStream, armFireThread is the one-line `= fireStream(...)` form (rf/g04-e2).
        val lineStart = shellSource.lastIndexOf('\n', site) + 1
        if (shellSource.substring(lineStart, shellSource.indexOf('\n', site).let { if (it < 0) shellSource.length else it }).contains("private fun armFireThread(")) return true
        val def = shellSource.indexOf("private fun armFireThread(")
        if (def < 0) return false
        val open = shellSource.indexOf('{', def)
        return site in open..matching(shellSource, open, '{', '}')
    }

    /** The `{ ... }` lambda that follows each `AdbdChurnNotice.around(...)` call's argument list. */
    private fun aroundBlocks(src: String): List<IntRange> =
        Regex("""AdbdChurnNotice\.around\(""").findAll(src).map { m ->
            val argsEnd = matching(src, m.range.last, '(', ')')
            val open = src.indexOf('{', argsEnd)
            open..matching(src, open, '{', '}')
        }.toList()

    private fun matching(src: String, openAt: Int, open: Char, close: Char): Int {
        var depth = 0
        var i = openAt
        var inString = false
        while (i < src.length) {
            val c = src[i]
            if (c == '"' && src.getOrNull(i - 1) != '\\') inString = !inString
            if (!inString) {
                if (c == open) depth++
                if (c == close && --depth == 0) return i
            }
            i++
        }
        error("unbalanced $open at $openAt")
    }

    private fun stripComments(src: String): String =
        src.replace(Regex("""/\*[\s\S]*?\*/"""), " ").lines().joinToString("\n") { line ->
            val t = line.trimStart()
            if (t.startsWith("//")) "" else line
        }
}
