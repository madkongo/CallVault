/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.launch
import org.junit.Test

/** W1-G02 §4c: phase A bounded for the next start, phase B never blocks it, one call finishes at a time. */
class CallFinishQueueTest {

    private val scope: kotlinx.coroutines.CoroutineScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)

    @Test
    fun a_start_waits_for_the_last_calls_capture_to_stop_and_not_for_its_saving() {
        val queue = CallFinishQueue()
        val savingMayEnd = CountDownLatch(1)
        val savingEnded = CountDownLatch(1)
        queue.enqueue(scope) { job ->
            job.markCaptureStopped() // phase A over
            savingMayEnd.await(10, TimeUnit.SECONDS) // phase B: a long save
            savingEnded.countDown()
        }
        val wait = queue.awaitCaptureStopped(2_000L)
        assertTrue("the start went on once the capture was stopped", wait != CallFinishQueue.Wait.TIMED_OUT)
        assertEquals("the saving is still running: the start never waited for it", 1L, savingEnded.count)
        savingMayEnd.countDown()
        assertTrue(savingEnded.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun the_wait_for_a_capture_that_does_not_stop_is_bounded() {
        val queue = CallFinishQueue()
        val release = CountDownLatch(1)
        queue.enqueue(scope) { release.await(10, TimeUnit.SECONDS) }
        assertEquals(CallFinishQueue.Wait.TIMED_OUT, queue.awaitCaptureStopped(150L))
        release.countDown()
    }

    @Test
    fun a_work_that_throws_still_opens_the_latch() {
        val queue = CallFinishQueue()
        queue.enqueue(scope) { throw IllegalStateException("boom") }
        assertTrue(queue.awaitCaptureStopped(2_000L) != CallFinishQueue.Wait.TIMED_OUT)
    }

    @Test
    fun nothing_pending_does_not_wait() {
        assertEquals(CallFinishQueue.Wait.NOTHING_PENDING, CallFinishQueue().awaitCaptureStopped(5_000L))
    }

    @Test
    fun calls_finish_one_at_a_time_in_order() {
        val queue = CallFinishQueue()
        val running = AtomicInteger(0)
        val maxRunning = AtomicInteger(0)
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val done = CountDownLatch(3)
        for (n in 1..3) {
            queue.enqueue(scope) {
                maxRunning.accumulateAndGet(running.incrementAndGet()) { a, b -> maxOf(a, b) }
                Thread.sleep(20)
                order += n
                running.decrementAndGet()
                done.countDown()
            }
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, maxRunning.get())
        assertEquals(listOf(1, 2, 3), order)
        assertFalse(queue.awaitCaptureStopped(2_000L) == CallFinishQueue.Wait.TIMED_OUT)
    }

    @Test
    fun a_slow_after_call_step_on_its_own_scope_does_not_delay_the_next_calls_release() {
        val queue = CallFinishQueue()
        val slowSaveMayEnd = CountDownLatch(1)
        val bReleased = CountDownLatch(1)
        queue.enqueue(scope) { job ->
            job.markCaptureStopped() // A's release
            scope.launch { slowSaveMayEnd.await(10, TimeUnit.SECONDS) } // A's afterRelease: its own scope, as the service does
        }
        queue.enqueue(scope) { job ->
            bReleased.countDown() // B's release
            job.markCaptureStopped()
        }
        assertTrue("B released while A's save is still running", bReleased.await(2, TimeUnit.SECONDS))
        slowSaveMayEnd.countDown()
    }
}
