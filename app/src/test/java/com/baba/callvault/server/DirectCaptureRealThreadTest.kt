/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.encoder.EncoderIo
import com.baba.callvault.server.encoder.EncoderPump
import com.baba.callvault.server.encoder.OutputEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569 r4, design §8 T29 and T30: the real watch THREAD, the real reader and the real encoder on real threads, with a mode read that
 * blocks the way a binder call does. Every wait is a latch or a join with a timeout; nothing sleeps to "let something happen" except the one
 * wait for the 3 s decision limit, which is the thing under test.
 */
class DirectCaptureRealThreadTest {

    private class RealPort(private val id: Int, private val dies: AtomicBoolean) : CapturePort {
        @Volatile var released = false
        override fun read(buf: ByteArray, len: Int): Int {
            try { Thread.sleep(20) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
            if (released) return -6
            if (dies.get() && id == 1) return -6
            java.util.Arrays.fill(buf, 0, minOf(len, 4096), 1.toByte())
            return minOf(len, 4096)
        }
        override val bufferSizeInFrames: Int get() = 3_840
        override fun timestamp(): Pair<Long, Long>? = null
        override fun onRoutingChanged(listener: () -> Unit): (() -> Unit)? = null
        override val isRecording: Boolean get() = !released
        override fun stopAndRelease(): Throwable? { released = true; return null }
    }

    private class NullIo : EncoderIo {
        val fed = AtomicInteger()
        override fun dequeueInput(timeoutUs: Long): Int = 0
        override fun queueInput(index: Int, data: ByteArray, length: Int, ptsUs: Long) { fed.incrementAndGet() }
        override fun queueEos(index: Int) {}
        override fun dequeueOutput(timeoutUs: Long): OutputEvent = OutputEvent.TryAgain
        override fun startMuxer() {}
        override fun writeAndRelease(index: Int, size: Int, config: Boolean, toMuxer: Boolean) {}
        override fun stopCodec() {}
        override fun releaseCodec() {}
        override fun stopMuxer() {}
        override fun releaseMuxer() {}
    }

    /** Blocks like a binder call does: an interrupt does not end it. Released by [release]. */
    private class BinderLikeBlock {
        private val gate = CountDownLatch(1)
        @Volatile var blocking = false
        val entered = CountDownLatch(1)
        fun await() {
            if (!blocking) return
            entered.countDown()
            var rounds = 0
            while (rounds++ < 600) {
                try { if (gate.await(100, TimeUnit.MILLISECONDS)) return } catch (e: InterruptedException) { /* a binder call does not hear it */ }
            }
        }
        fun release() = gate.countDown()
    }

    private class Rig(readMode: BinderLikeBlock, val budget: StuckBudgetImpl = StuckBudgetImpl()) {
        val stop = AtomicBoolean(false)
        val stopLatch = CountDownLatch(1)
        val dies = AtomicBoolean(false)
        val log = CaptureRecoveryLog { "test" }
        val opened = CountDownLatch(1)
        val ports = ArrayList<RealPort>()
        val io = NullIo()
        val finished = AtomicBoolean(false)
        val queue = DirectCaptureConfig.newQueue(2)
        val slot = RecordSlot<Held> { it.port.stopAndRelease() }
        val time = object : ReaderTime {
            override fun nowMs(): Long = System.nanoTime() / 1_000_000L
            override fun park(ms: Long): Boolean = try { stopLatch.await(ms, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { true }
        }
        val watch = DirectModeWatch(
            readMode = { readMode.await(); ModeReadResult(CallMode.IN_CALL, null) },
            readWitness = { f -> Witness(true, if (f) false else null, if (f) false else null, "shell", probed = f) },
            clock = time::nowMs, hasComposite = false, log = log, budget = budget,
        )
        val opener = object : CaptureOpener {
            override fun open(firstChannels: Int): OpenedDirect? = OpenedDirect(RealPort(ports.size + 1, dies).also { ports += it }, 2).also { opened.countDown() }
            override fun start(port: CapturePort) {}
        }
        val host = object : ReadLoopHost {
            override fun readFaults(line: String) {}
            override fun finishComposite() {}
            override fun readerFinished() { finished.set(true) }
            override fun diagnostics(line: String) {}
        }
        val loop = DirectReadLoop(slot, queue, null, host, opener, watch, time, stopped = { stop.get() }, recoveryLog = log, dispose = { val e = it.port.stopAndRelease(); e })
        val encoder = DirectEncodeLoop(
            queue, EncoderPump(io), captureChannels = 2, encodeChannels = 1, liveRun = LiveCaptureZeroRun.begin(),
            readerFinished = { finished.get() }, faults = DebugFaults.NONE, stopping = { stop.get() },
        )
        val first = RealPort(1, dies).also { ports += it }
        lateinit var readThread: Thread
        lateinit var encodeThread: Thread

        fun start() {
            slot.install(Held(first, CaptureAudit.opened("real thread test"), 2)) { true }
            watch.start()
            encodeThread = Thread { encoder.run() }.apply { isDaemon = true; name = "test-encode"; start() }
            readThread = Thread { loop.run() }.apply { isDaemon = true; name = "test-read"; start() }
        }

        /** A stop as the session does it: the flag, the latch, then bounded joins. */
        fun stop(): Long {
            val t0 = System.nanoTime()
            stop.set(true)
            stopLatch.countDown()
            watch.close()
            readThread.join(5_000)
            encodeThread.join(5_000)
            return (System.nanoTime() - t0) / 1_000_000L
        }
    }

    @Test
    fun `T29 a mode read that blocks keeps the record, a late completion lets the reopen happen, the stuck count returns to 0, and a stop finishes both loops`() {
        val block = BinderLikeBlock()
        val rig = Rig(block)
        rig.start()
        Thread.sleep(300) // the first read completed and said IN_CALL
        block.blocking = true
        rig.dies.set(true)
        assertTrue("the watch's next read is in the binder call", block.entered.await(10, TimeUnit.SECONDS))
        Thread.sleep(3_600) // past the 3 s decision limit: the asker has called the read stuck
        assertEquals("one hung read counted", 1, rig.budget.stuckCount())
        assertEquals("the dead record is kept, not released", 0, rig.first.let { if (it.released) 1 else 0 })
        assertEquals("no second capture was opened", 1, rig.ports.size)

        block.blocking = false
        block.release()
        assertTrue("the reopen happens once the read comes back", rig.opened.await(15, TimeUnit.SECONDS))
        val stopMs = rig.stop()

        assertTrue("stop took $stopMs ms", stopMs < 5_000L)
        assertFalse("the reader finished", rig.readThread.isAlive)
        assertFalse("the encoder finished", rig.encodeThread.isAlive)
        assertTrue(rig.finished.get())
        assertEquals("the stuck count is back to 0", 0, rig.budget.stuckCount())
        val text = rig.log.drain()
        assertTrue(text, text.contains("mode-unreadable(timeout)") || text.contains("mode-unreadable(stuck)") || text.contains("direct hold"))
    }

    @Test
    fun `T30 a mode read that never returns does not delay a stop, the encoder finishes, and the watch thread is left behind as a daemon`() {
        val block = BinderLikeBlock()
        val rig = Rig(block)
        block.blocking = true
        rig.start()
        assertTrue(block.entered.await(10, TimeUnit.SECONDS))
        Thread.sleep(200) // some audio flows meanwhile

        val stopMs = rig.stop()

        assertTrue("stop took $stopMs ms", stopMs < 4_000L)
        assertFalse(rig.readThread.isAlive)
        assertFalse("the encode loop finished", rig.encodeThread.isAlive)
        assertTrue("the queue was closed for the encoder", rig.queue.isClosed)
        val watchThread = Thread.getAllStackTraces().keys.firstOrNull { it.name == DirectModeWatch.THREAD_NAME }
        assertTrue("the watch thread is still in its call", watchThread != null && watchThread.isAlive && watchThread.isDaemon)
        block.release()
        watchThread?.join(5_000)
    }
}
