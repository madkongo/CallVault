package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeederJoinTest {

    @Test
    fun `cooperative threads are all joined and none is left`() {
        val threads = List(2) { Thread { try { Thread.sleep(10_000) } catch (_: InterruptedException) { } }.apply { isDaemon = true; start() } }
        assertEquals(0, FeederJoin.joinAll(threads, budgetMs = 500))
        assertTrue(threads.none { it.isAlive })
    }

    @Test
    fun `a thread stuck in a read is waited for only as long as the budget`() {
        val stuck = Thread {
            val end = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < end) { try { Thread.sleep(20) } catch (_: InterruptedException) { } }
        }.apply { isDaemon = true; start() }
        val began = System.nanoTime()
        val left = FeederJoin.joinAll(listOf(stuck), budgetMs = 300)
        val tookMs = (System.nanoTime() - began) / 1_000_000L
        assertEquals(1, left)
        assertTrue("took ${tookMs}ms", tookMs in 250..1_200)
    }

    @Test
    fun `the budget is shared across threads, not per thread`() {
        val stuck = List(3) {
            Thread {
                val end = System.nanoTime() + 3_000_000_000L
                while (System.nanoTime() < end) { try { Thread.sleep(20) } catch (_: InterruptedException) { } }
            }.apply { isDaemon = true; start() }
        }
        val began = System.nanoTime()
        assertEquals(3, FeederJoin.joinAll(stuck, budgetMs = 300))
        assertTrue((System.nanoTime() - began) / 1_000_000L < 900)
    }

    @Test
    fun `no threads, or ones already finished, return at once`() {
        assertEquals(0, FeederJoin.joinAll(emptyList(), 500))
        val done = Thread { }.also { it.start(); it.join() }
        assertEquals(0, FeederJoin.joinAll(listOf(done), 500))
    }
}
