/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569 debug hooks (device runs D2, D3 and the rest): they exist only in a debug build, and each does exactly what its name says. */
class DirectFaultHooksTest {

    private class StubPort(val results: List<Int> = List(100) { 4096 }) : CapturePort {
        var next = 0
        override fun read(buf: ByteArray, len: Int): Int = results[next++]
        override val bufferSizeInFrames = 3_840
        override fun timestamp(): Pair<Long, Long>? = null
        override fun onRoutingChanged(listener: () -> Unit): (() -> Unit)? = null
        override val isRecording = true
        override fun stopAndRelease(): Throwable? = null
    }

    private class StubOpener : CaptureOpener {
        var opens = 0
        override fun open(firstChannels: Int): OpenedDirect? { opens++; return OpenedDirect(StubPort(), firstChannels) }
        override fun start(port: CapturePort) {}
    }

    private fun faults(prop: String) = DebugFaults.parse(prop, debug = true)

    @Test
    fun `a release build parses neither hook, whatever the property says`() {
        val prop = "direct_read_dead=30000:1500:-6,direct_reopen_fail=3,direct_zero_run=1000:5000,direct_mode=1000:3:9000,direct_mode_slow=1000:5000:60000"
        assertEquals(DebugFaults.NONE, DebugFaults.parse(prop, debug = false))
        val none = DebugFaults.parse(prop, debug = false)
        assertNull(DirectFaultHooks.readDead(none))
        assertNull(DirectFaultHooks.zeroRun(none))
        assertNull(DirectFaultHooks.forcedMode(none))
        assertNull(DirectFaultHooks.slowMode(none))
        val modeRead: () -> ModeReadResult = { ModeReadResult(2) }
        assertSame("no hook, the very same mode read", modeRead, DirectFaultHooks.modeRead(modeRead, none))
        val modeSource: () -> Int? = { 2 }
        assertSame("no hook, the very same mode source", modeSource, DirectFaultHooks.mode(modeSource, none))
        val port = StubPort()
        val opener = StubOpener()
        assertSame("no hook, the very same port", port, DirectFaultHooks.port(port, none))
        assertSame("no hook, the very same opener", opener, DirectFaultHooks.opener(opener, none))
    }

    @Test
    fun `current reads the property only in a debug build`() {
        val src = listOf(File("src/main/java/com/baba/callvault/server/DebugFaults.kt"), File("app/src/main/java/com/baba/callvault/server/DebugFaults.kt")).first { it.isFile }.readText()
        assertTrue("the only reader of the property is gated on BuildConfig.DEBUG", src.contains("if (!BuildConfig.DEBUG) return NONE"))
    }

    @Test
    fun `nothing but the factory builds a hook wrapper, and the session reaches it only through the factory`() {
        val dir = listOf(File("src/main/java/com/baba/callvault"), File("app/src/main/java/com/baba/callvault")).first { it.isDirectory }
        val offenders = dir.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "DirectFaultHooks.kt" }
            .filter { f -> f.readText().let { it.contains("DeadWindowPort(") || it.contains("FailingOpener(") || it.contains("ForcedModeSource(") } }.map { it.name }.toList()
        assertEquals(emptyList<String>(), offenders)
        val session = File(dir, "server/DirectAudioRecorderSession.kt").readText()
        assertTrue(session.contains("DirectFaultHooks.port(") && session.contains("DirectFaultHooks.opener("))
    }

    @Test
    fun `direct_read_dead is read as after, length and code, and garbled values are no hook`() {
        val d = DirectFaultHooks.readDead(faults("direct_read_dead=30000:1500:-6"))!!
        assertEquals(30_000L, d.afterMs); assertEquals(1_500L, d.lenMs); assertEquals(-6, d.code)
        assertEquals(-6, DirectFaultHooks.readDead(faults("direct_read_dead=100:200"))!!.code)
        for (bad in listOf("direct_read_dead=x:1:-6", "direct_read_dead=1:0:-6", "direct_read_dead=1:1:5", "direct_read_dead=-1:1:-6", "direct_read_dead")) {
            assertNull(bad, DirectFaultHooks.readDead(faults(bad)))
        }
    }

    @Test
    fun `the dead window returns the code for its length and then reads for real again`() {
        var now = 0L
        val inner = StubPort()
        val port = DirectFaultHooks.port(inner, faults("direct_read_dead=1000:500:-6"), nowMs = { now })
        assertEquals(4096, port.read(ByteArray(4096), 4096))
        now = 999; assertEquals(4096, port.read(ByteArray(4096), 4096))
        now = 1000; assertEquals(-6, port.read(ByteArray(4096), 4096))
        now = 1499; assertEquals(-6, port.read(ByteArray(4096), 4096))
        now = 1500; assertEquals(4096, port.read(ByteArray(4096), 4096))
        assertEquals("the inner record was read only outside the window", 3, inner.next)
    }

    @Test
    fun `direct_reopen_fail makes the first n opens fail and the rest pass through`() {
        val inner = StubOpener()
        val opener = DirectFaultHooks.opener(inner, faults("direct_reopen_fail=2"))
        assertNull(opener.open(2)); assertNull(opener.open(2))
        assertNotNull(opener.open(2))
        assertEquals(1, inner.opens)
        assertFalse(DirectFaultHooks.opener(inner, faults("enc_slow_eos")) !== inner)
    }

    @Test
    fun `direct_zero_run is a window of reads of 0 bytes and garbled values are no hook`() {
        val z = DirectFaultHooks.zeroRun(faults("direct_zero_run=2000:3000"))!!
        assertEquals(2_000L, z.afterMs); assertEquals(3_000L, z.lenMs); assertEquals(0, z.code)
        for (bad in listOf("direct_zero_run=x:1", "direct_zero_run=1:0", "direct_zero_run=-1:5", "direct_zero_run=5")) assertNull(bad, DirectFaultHooks.zeroRun(faults(bad)))
        var now = 0L
        val inner = StubPort()
        val port = DirectFaultHooks.port(inner, faults("direct_zero_run=1000:500"), nowMs = { now })
        assertEquals(4096, port.read(ByteArray(4096), 4096))
        now = 1_000; assertEquals(0, port.read(ByteArray(4096), 4096))
        now = 1_500; assertEquals(4096, port.read(ByteArray(4096), 4096))
    }

    @Test
    fun `direct_mode tells the forced mode once its time has come, and minus one is unreadable`() {
        var now = 0L
        val inner: () -> Int? = { 2 }
        val forced = DirectFaultHooks.mode(inner, faults("direct_mode=5000:3"), nowMs = { now })
        assertEquals(2, forced())
        now = 4_999; assertEquals(2, forced())
        now = 5_000; assertEquals(3, forced())
        val unreadable = DirectFaultHooks.mode(inner, faults("direct_mode=0:-1"), nowMs = { now })
        assertNull(unreadable())
        for (bad in listOf("direct_mode=x:3", "direct_mode=5", "direct_mode=-1:3", "direct_mode=5:-2")) assertNull(bad, DirectFaultHooks.forcedMode(faults(bad)))
    }

    @Test
    fun `direct_mode with an until time forces the mode only inside its window, and a window that ends before it starts is ignored`() {
        var now = 0L
        val read = DirectFaultHooks.modeRead({ ModeReadResult(2) }, faults("direct_mode=5000:3:8000"), nowMs = { now })
        assertEquals(2, read().mode)
        now = 5_000; assertEquals(3, read().mode)
        now = 7_999; assertEquals(3, read().mode)
        now = 8_000; assertEquals("the window is over", 2, read().mode)
        for (bad in listOf("direct_mode=5000:3:5000", "direct_mode=5000:3:4000", "direct_mode=5000:3:x")) assertNull(bad, DirectFaultHooks.forcedMode(faults(bad)))
    }

    @Test
    fun `direct_mode_slow takes its time only inside its window, ends on an interrupt, and bad values are ignored`() {
        var now = 0L
        val read = DirectFaultHooks.modeRead({ ModeReadResult(2) }, faults("direct_mode_slow=1000:120:3000"), nowMs = { now })
        now = 0; val t0 = System.nanoTime(); read(); assertTrue("outside the window it is not slow", (System.nanoTime() - t0) / 1_000_000L < 100)
        now = 1_000; val t1 = System.nanoTime(); read(); assertTrue("inside the window it takes the time", (System.nanoTime() - t1) / 1_000_000L >= 100)
        now = 3_000; val t2 = System.nanoTime(); read(); assertTrue("after the window it is not slow", (System.nanoTime() - t2) / 1_000_000L < 100)
        now = 1_500
        val sleeper = DirectFaultHooks.modeRead({ ModeReadResult(2) }, faults("direct_mode_slow=0:60000:100000"), nowMs = { now })
        val done = java.util.concurrent.CountDownLatch(1)
        val t = Thread { sleeper(); done.countDown() }.also { it.start() }
        Thread.sleep(50)
        t.interrupt()
        assertTrue("an interrupt ends the sleep", done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        for (bad in listOf("direct_mode_slow=0:0:5", "direct_mode_slow=5:100:5", "direct_mode_slow=x:1:9", "direct_mode_slow=1:2")) assertNull(bad, DirectFaultHooks.slowMode(faults(bad)))
    }

    @Test fun joinedWindows() {
        var now = 0L
        val port = DirectFaultHooks.port(StubPort(), faults("direct_zero_run=40000:300/40500:300")) { now }
        val results = listOf(0L, 40000L, 40300L, 40500L, 40800L).map { now = it; port.read(ByteArray(4096), 4096) }
        assertEquals(listOf(4096, 0, 4096, 0, 4096), results)
        assertNull(DirectFaultHooks.zeroRun(faults("direct_zero_run=1:2/2:2/3:2/4:2/5:2")))
    }
}
