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
        val prop = "direct_read_dead=30000:1500:-6,direct_reopen_fail=3"
        assertEquals(DebugFaults.NONE, DebugFaults.parse(prop, debug = false))
        val none = DebugFaults.parse(prop, debug = false)
        assertNull(DirectFaultHooks.readDead(none))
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
            .filter { f -> f.readText().let { it.contains("DeadWindowPort(") || it.contains("FailingOpener(") } }.map { it.name }.toList()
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
}
