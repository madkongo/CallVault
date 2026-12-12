/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** When the origin is read at all (W3-G13 §4.3, sample step 1): not for a root server, not during a call. */
class ShizukuOriginSampleTest {

    @org.junit.Before @org.junit.After
    fun freeTheReadSlot() = BoundedCall.forgetForTest()

    private val dir = "/data/app/~~A==/moe.shizuku.privileged.api-B=="
    private val proven = ShizukuOrigin.Proven(dir)

    @Test
    fun `a root server is not read and is told as root`() {
        var read = false
        val o = ShizukuOriginSample.sample({ 0 }, { null }, { listOf(dir) }) { read = true; proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.ROOT_SERVER), o)
        assertFalse(read)
    }

    @Test
    fun `a call or recording up skips the read`() {
        for (block in CallBlock.values().filter { it != CallBlock.UNREADABLE }) {
            var read = false
            val o = ShizukuOriginSample.sample({ 2000 }, { block }, { listOf(dir) }) { read = true; proven }
            assertEquals("for $block", ShizukuOrigin.Unknown(OriginWhy.CALL), o)
            assertFalse("for $block", read)
        }
    }

    @Test
    fun `a call up is judged before any binder call to Shizuku for its uid`() {
        // M1: a ringing call must never wait on Shizuku.getUid (a binder call capped at 1.5 s).
        var uidAsked = false
        val o = ShizukuOriginSample.sample({ uidAsked = true; 2000 }, { CallBlock.CALL_UP }, { listOf(dir) }) { proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL), o)
        assertFalse(uidAsked)
    }

    @Test
    fun `an unreadable call state is told as unreadable, not as a call that is up`() {
        var uidAsked = false
        val o = ShizukuOriginSample.sample({ uidAsked = true; 2000 }, { CallBlock.UNREADABLE }, { listOf(dir) }) { proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL_UNREADABLE), o)
        assertFalse(uidAsked)
    }

    @Test
    fun `a call state read that throws is unreadable and reads nothing`() {
        var read = false
        val o = ShizukuOriginSample.sample({ 2000 }, { throw IllegalStateException("x") }, { listOf(dir) }) { read = true; proven }
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL_UNREADABLE), o)
        assertFalse(read)
    }

    @Test
    fun `a shell-uid server is read over the candidate dirs`() {
        var asked: List<String>? = null
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { listOf(dir) }) { asked = it; proven }
        assertEquals(proven, o)
        assertEquals(listOf(dir), asked)
    }

    @Test
    fun `an unreadable uid is read anyway, with the cap`() {
        var read = false
        val o = ShizukuOriginSample.sample({ null }, { null }, { listOf(dir) }) { read = true; proven }
        assertEquals(proven, o)
        assertEquals(true, read)
    }

    @Test
    fun `no candidate dirs is unproven without a read`() {
        var read = false
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { emptyList() }) { read = true; proven }
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES), o)
        assertFalse(read)
    }

    @Test
    fun `candidate dirs that cannot be listed are unknown, not proven, and say so`() {
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { throw SecurityException("x") }) { proven }
        assertEquals(OriginWhy.CANDIDATES_FAILED, o.whyNot)
        assertEquals(SecurityException::class.java, (o as ShizukuOrigin.Unknown).cause?.javaClass)
    }

    @Test
    fun `a read that throws is unknown`() {
        val o = ShizukuOriginSample.sample({ 2000 }, { null }, { listOf(dir) }) { throw IllegalStateException("x") }
        assertEquals(OriginWhy.NO_ANSWER, o.whyNot)
        assertEquals(IllegalStateException::class.java, (o as ShizukuOrigin.Unknown).cause?.javaClass)
    }

    @Test
    fun `merging two origins proves only the same dir twice`() {
        val other = ShizukuOrigin.Proven("/data/app/~~C==/fork-D==")
        assertEquals(proven, ShizukuOrigin.merge(proven, proven))
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.AMBIGUOUS), ShizukuOrigin.merge(proven, other))
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL), ShizukuOrigin.merge(proven, ShizukuOrigin.Unknown(OriginWhy.CALL)))
        assertEquals(ShizukuOrigin.Unproven(OriginWhy.NO_MATCH), ShizukuOrigin.merge(ShizukuOrigin.Unknown(OriginWhy.CALL), ShizukuOrigin.Unproven(OriginWhy.NO_MATCH)))
        assertEquals(ShizukuOrigin.Unknown(OriginWhy.CALL), ShizukuOrigin.merge(proven, ShizukuOrigin.Unknown(OriginWhy.CALL)))
    }

    // ---- the shell run: why a read did not answer (2026-12-03 emulator smoke: the log said only "did not answer") ----------

    private fun shell(text: String) = ShizukuOriginSample.OpenedShell(java.io.ByteArrayInputStream(text.toByteArray())) {}

    @Test
    fun `a shell that prints text answers with it`() {
        val a = ShizukuOriginSample.runShell("c", 2_000) { shell("end\n") }
        assertEquals(ShizukuServerOrigin.ShellAnswer.Text("end\n"), a)
    }

    @Test
    fun `a shell that cannot be opened is a shell failure`() {
        val boom = java.io.IOException("closed")
        val a = ShizukuOriginSample.runShell("c", 2_000) { throw boom }
        assertEquals(ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.SHELL_OPEN_FAILED, boom), a)
    }

    @Test
    fun `a shell that breaks while read is a read failure carrying the exception`() {
        val a = ShizukuOriginSample.runShell("c", 2_000) {
            ShizukuOriginSample.OpenedShell(object : java.io.InputStream() { override fun read(): Int = throw java.io.IOException("reset") }) {}
        } as ShizukuServerOrigin.ShellAnswer.Failed
        assertEquals(OriginWhy.SHELL_READ_FAILED, a.why)
        assertEquals(java.io.IOException::class.java, a.cause?.javaClass)
    }

    @Test
    fun `a shell that closes with no output is an empty output`() {
        val a = ShizukuOriginSample.runShell("c", 2_000) { shell("") }
        assertEquals(ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.EMPTY_OUTPUT), a)
    }

    @Test
    fun `a shell that never ends is a timeout and its stream is closed`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val stuck = object : java.io.InputStream() {
            override fun read(): Int { release.await(); return -1 }
        }
        val a = ShizukuOriginSample.runShell("c", 100) { ShizukuOriginSample.OpenedShell(stuck) { closed.set(true); release.countDown() } }
        assertEquals(ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.TIMED_OUT), a)
        assertEquals(true, closed.get())
    }

    @Test
    fun `a second read while the first still runs is busy`() {
        BoundedCall.forgetForTest()
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val first = Thread {
            ShizukuOriginSample.runShell("c", 10_000) {
                ShizukuOriginSample.OpenedShell(object : java.io.InputStream() {
                    override fun read(): Int { inside.countDown(); release.await(); return -1 }
                }) {}
            }
        }.apply { start() }
        assertEquals(true, inside.await(10, java.util.concurrent.TimeUnit.SECONDS))
        val second = ShizukuOriginSample.runShell("c", 100) { shell("end\n") }
        release.countDown()
        first.join(10_000)
        BoundedCall.forgetForTest()
        assertEquals(ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.BUSY), second)
    }

    @Test
    fun `every reason a read can fail has its own word, none the old catch-all`() {
        val typed = listOf(
            OriginWhy.NO_CONNECTION, OriginWhy.SHELL_OPEN_FAILED, OriginWhy.SHELL_READ_FAILED, OriginWhy.TIMED_OUT, OriginWhy.EMPTY_OUTPUT,
            OriginWhy.NO_END_MARKER, OriginWhy.NO_SERVER_PID, OriginWhy.UNREADABLE, OriginWhy.BUSY, OriginWhy.CANDIDATES_FAILED,
        )
        assertEquals(typed.size, typed.map { it.word }.distinct().size)
        assertEquals(false, typed.any { it.word == OriginWhy.NO_ANSWER.word })
    }

    @Test
    fun `the shell is opened on the calling thread, only the read is bounded on the worker (the open is thread-affine in the real stack)`() {
        val caller = Thread.currentThread()
        var openedOn: Thread? = null
        val a = ShizukuOriginSample.runShell("c", 2_000) {
            openedOn = Thread.currentThread()
            if (Thread.currentThread() !== caller) throw java.io.IOException("refused: not the thread that holds the lease")
            shell("end\n")
        }
        assertEquals(ShizukuServerOrigin.ShellAnswer.Text("end\n"), a)
        assertEquals(caller, openedOn)
    }

    // ---- the stream that never ends: libadb keeps a stream whose output and close arrived together open for a reader (2026-12-03 r2) ----

    /** Delivers [text] and then stays open: no EOF, no exception, until [release]. */
    private class NeverEnding(text: String, private val release: java.util.concurrent.CountDownLatch) : java.io.InputStream() {
        private val bytes = java.io.ByteArrayInputStream(text.toByteArray())
        override fun read(): Int = bytes.read().let { if (it >= 0) it else { release.await(); -1 } }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            bytes.read(b, off, len).let { if (it >= 0) it else { release.await(); -1 } }
    }

    @Test
    fun `an answer that ends with the end marker is taken even though the stream never closes`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val a = ShizukuOriginSample.runShell("c", 2_000) {
            ShizukuOriginSample.OpenedShell(NeverEnding("hit:$dir\nend\n", release)) { release.countDown() }
        }
        release.countDown()
        assertEquals(ShizukuServerOrigin.ShellAnswer.Text("hit:$dir\nend\n"), a)
        assertEquals(proven, ShizukuServerOrigin.read(listOf(dir)) { a })
    }

    @Test
    fun `an answer that arrives in pieces is complete at the end marker`() {
        val pieces = java.util.ArrayDeque(listOf("hit:$dir\n", "en", "d\n"))
        val release = java.util.concurrent.CountDownLatch(1)
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val next = pieces.poll() ?: run { release.await(); return -1 }
                next.toByteArray().copyInto(b, off); return next.length
            }
        }
        val a = ShizukuOriginSample.runShell("c", 2_000) { ShizukuOriginSample.OpenedShell(input) { release.countDown() } }
        release.countDown()
        assertEquals(ShizukuServerOrigin.ShellAnswer.Text("hit:$dir\nend\n"), a)
    }

    @Test
    fun `an exception after the end marker does not undo the answer`() {
        var first = true
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!first) throw java.io.IOException("Stream closed.")
                first = false
                val t = "hit:$dir\nend\n".toByteArray(); t.copyInto(b, off); return t.size
            }
        }
        val a = ShizukuOriginSample.runShell("c", 2_000) { ShizukuOriginSample.OpenedShell(input) {} }
        assertEquals(ShizukuServerOrigin.ShellAnswer.Text("hit:$dir\nend\n"), a)
    }

    @Test
    fun `an exception before the end marker is a read failure, not an answer`() {
        var first = true
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!first) throw java.io.IOException("Stream closed.")
                first = false
                val t = "hit:$dir\n".toByteArray(); t.copyInto(b, off); return t.size
            }
        }
        val a = ShizukuOriginSample.runShell("c", 2_000) { ShizukuOriginSample.OpenedShell(input) {} } as ShizukuServerOrigin.ShellAnswer.Failed
        assertEquals(OriginWhy.SHELL_READ_FAILED, a.why)
    }

    @Test
    fun `a stream that never delivers the end marker still times out`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val a = ShizukuOriginSample.runShell("c", 100) {
            ShizukuOriginSample.OpenedShell(NeverEnding("hit:$dir\n", release)) { release.countDown() }
        }
        assertEquals(ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.TIMED_OUT), a)
    }
}
