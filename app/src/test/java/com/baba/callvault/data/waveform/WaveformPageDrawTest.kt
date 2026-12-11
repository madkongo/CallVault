/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.waveform

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.db.RecordingWaveformEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.waveform.RecordingExtrasRepository.DrawFile
import com.baba.callvault.data.waveform.RecordingExtrasRepository.DrawRequest
import com.baba.callvault.data.waveform.RecordingExtrasRepository.DrawResult
import com.baba.callvault.testing.IsolatedDbRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G11-C §4.1 (N2-135, #379): a page the user opened draws even where a background draw failed, one decode runs at a time in the
 * whole process, a background decode steps aside for a waiting page, and leaving the page cancels its decode.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WaveformPageDrawTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dao get() = TranscriptDatabase.get(context).noteDao()
    private val uri: Uri = Uri.parse("content://callvault.test/page-draw")
    private val peaks = floatArrayOf(0.2f, 0.9f, 0.4f)
    private val file = DrawFile(size = 1_000L, modifiedAt = 5_000L)

    @Before
    fun fresh() {
        WaveformDecodePermit.forgetForTest()
        RecordingExtrasRepository.forgetPageDrawFailuresForTest()
    }

    @After
    fun restore() {
        RecordingExtrasRepository.drawer = { c, u, cp -> RecordingExtrasRepository.defaultDrawerForTest(c, u, cp) }
        WaveformDecodePermit.forgetForTest()
        RecordingExtrasRepository.forgetPageDrawFailuresForTest()
    }

    private suspend fun markFailed(name: String, at: Long = System.currentTimeMillis()) =
        dao.upsertWaveform(RecordingWaveformEntry(displayName = name, peaks = "", updatedAt = at))

    /** Walks "windows" until the check asks it to stop (it throws); bounded, so a missing check fails the test instead of hanging it. */
    private fun spinUntilAsked(checkpoint: () -> Unit): FloatArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) { checkpoint(); Thread.sleep(2) }
        error("the decode was never asked to stop")
    }

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "never became true: $what" }
            Thread.sleep(5)
        }
    }

    @Test
    fun a_page_draw_ignores_a_fresh_failure_marker_and_replaces_it() = runBlocking {
        val name = "page-ignores-marker.ogg"
        markFailed(name)
        RecordingExtrasRepository.drawer = { _, _, _ -> peaks }

        val result = RecordingExtrasRepository.draw(context, name, uri, DrawRequest.PAGE, file)

        assertEquals(DrawResult.DREW, result)
        assertTrue("the good shape replaced the marker", dao.waveform(name)!!.isNotBlank())
    }

    @Test
    fun a_background_draw_still_honours_a_fresh_marker() = runBlocking {
        val name = "background-honours-marker.ogg"
        markFailed(name)
        val calls = AtomicInteger()
        RecordingExtrasRepository.drawer = { _, _, _ -> calls.incrementAndGet(); peaks }

        val result = RecordingExtrasRepository.draw(context, name, uri, DrawRequest.BACKGROUND)

        assertEquals(DrawResult.SETTLED, result)
        assertEquals(0, calls.get())
    }

    @Test
    fun a_page_draw_that_failed_this_run_is_not_repeated_for_the_same_file_but_is_for_a_changed_one() = runBlocking {
        val name = "page-failed-once.ogg"
        val calls = AtomicInteger()
        RecordingExtrasRepository.drawer = { _, _, _ -> calls.incrementAndGet(); error("unreadable") }

        assertEquals(DrawResult.FAILED, RecordingExtrasRepository.draw(context, name, uri, DrawRequest.PAGE, file))
        assertEquals("the failure left the marker", "", dao.waveform(name))
        assertEquals(DrawResult.SKIPPED_FAILED_BEFORE, RecordingExtrasRepository.draw(context, name, uri, DrawRequest.PAGE, file))
        assertEquals(1, calls.get())

        // The file changed (a size or an mtime): it is a different file, so it is tried again.
        assertEquals(DrawResult.FAILED, RecordingExtrasRepository.draw(context, name, uri, DrawRequest.PAGE, DrawFile(2_000L, 5_000L)))
        assertEquals(2, calls.get())
    }

    @Test
    fun a_page_draw_tries_again_when_the_marker_is_older_than_a_day() = runBlocking {
        val name = "page-old-marker.ogg"
        val calls = AtomicInteger()
        RecordingExtrasRepository.drawer = { _, _, _ -> calls.incrementAndGet(); error("unreadable") }
        RecordingExtrasRepository.draw(context, name, uri, DrawRequest.PAGE, file)
        markFailed(name, at = System.currentTimeMillis() - 25L * 60 * 60 * 1000)

        assertEquals(DrawResult.FAILED, RecordingExtrasRepository.draw(context, name, uri, DrawRequest.PAGE, file))
        assertEquals(2, calls.get())
    }

    @Test
    fun a_background_draw_is_told_to_retry_while_another_decode_holds_the_right() = runBlocking {
        assertTrue(WaveformDecodePermit.tryAcquireBackground())
        try {
            RecordingExtrasRepository.drawer = { _, _, _ -> peaks }
            assertEquals(DrawResult.BUSY, RecordingExtrasRepository.draw(context, "busy.ogg", uri, DrawRequest.BACKGROUND))
            assertNull("a busy draw writes nothing", dao.waveform("busy.ogg"))
        } finally {
            WaveformDecodePermit.release()
        }
    }

    @Test
    fun two_decodes_never_run_at_once() = runBlocking {
        val active = AtomicInteger()
        val most = AtomicInteger()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        RecordingExtrasRepository.drawer = { _, _, _ ->
            val now = active.incrementAndGet()
            most.updateAndGet { maxOf(it, now) }
            entered.countDown()
            gate.await(20, TimeUnit.SECONDS)
            active.decrementAndGet()
            peaks
        }
        val first = async(Dispatchers.Default) { RecordingExtrasRepository.draw(context, "one-a.ogg", uri, DrawRequest.PAGE, file) }
        entered.await(20, TimeUnit.SECONDS)
        val second = async(Dispatchers.Default) { RecordingExtrasRepository.draw(context, "one-b.ogg", uri, DrawRequest.PAGE, file) }
        until("the second page is waiting") { WaveformDecodePermit.pageIsWaiting }
        gate.countDown()

        assertEquals(DrawResult.DREW, first.await())
        assertEquals(DrawResult.DREW, second.await())
        assertEquals(1, most.get())
    }

    @Test
    fun a_background_decode_steps_aside_for_a_waiting_page_and_writes_nothing() = runBlocking {
        val entered = CountDownLatch(1)
        val background = "https://callvault.test/background"
        RecordingExtrasRepository.drawer = { _, u, checkpoint ->
            if (u.toString() == background) {
                entered.countDown()
                spinUntilAsked(checkpoint)
            } else peaks
        }
        val bg = async(Dispatchers.Default) { RecordingExtrasRepository.draw(context, "bg-yields.ogg", Uri.parse(background), DrawRequest.BACKGROUND) }
        entered.await(20, TimeUnit.SECONDS)
        val page = async(Dispatchers.Default) { RecordingExtrasRepository.draw(context, "page-wins.ogg", uri, DrawRequest.PAGE, file) }

        assertEquals(DrawResult.YIELDED, bg.await())
        assertEquals(DrawResult.DREW, page.await())
        assertNull("a decode that stepped aside leaves no marker", dao.waveform("bg-yields.ogg"))
        assertNotNull(dao.waveform("page-wins.ogg"))
    }

    @Test
    fun leaving_the_page_cancels_its_decode_and_frees_the_right_with_no_marker() = runBlocking {
        val entered = CountDownLatch(1)
        val stoppedByTheCheck = java.util.concurrent.atomic.AtomicBoolean(false)
        RecordingExtrasRepository.drawer = { _, _, checkpoint ->
            entered.countDown()
            try {
                spinUntilAsked(checkpoint)
            } catch (e: kotlinx.coroutines.CancellationException) {
                stoppedByTheCheck.set(true) // the between-windows check is what ended it, not the bounded spin running out
                throw e
            }
        }
        val page = launch(Dispatchers.Default) { RecordingExtrasRepository.draw(context, "left.ogg", uri, DrawRequest.PAGE, file) }
        entered.await(20, TimeUnit.SECONDS)

        page.cancelAndJoin()

        assertTrue("the decode stopped at its next window check", stoppedByTheCheck.get())
        assertNull("a cancelled draw writes no marker", dao.waveform("left.ogg"))
        RecordingExtrasRepository.drawer = { _, _, _ -> peaks }
        assertEquals("the right was given back", DrawResult.DREW, RecordingExtrasRepository.draw(context, "next.ogg", uri, DrawRequest.BACKGROUND))
    }

    @Test
    fun a_page_that_is_left_while_it_waits_no_longer_holds_background_draws_back() = runBlocking {
        assertTrue(WaveformDecodePermit.tryAcquireBackground())
        try {
            RecordingExtrasRepository.drawer = { _, _, _ -> peaks }
            val waiting = launch(Dispatchers.Default) { RecordingExtrasRepository.draw(context, "left-waiting.ogg", uri, DrawRequest.PAGE, file) }
            until("the page is waiting") { WaveformDecodePermit.pageIsWaiting }

            waiting.cancelAndJoin()

            assertFalse("a cancelled waiter must not leave the counter up", WaveformDecodePermit.pageIsWaiting)
        } finally {
            WaveformDecodePermit.release()
        }
    }

    @Test
    fun the_page_work_has_one_name_per_recording() {
        assertEquals("waveform_page_a.ogg", WaveformDrawWorker.pageWorkName("a.ogg"))
        assertFalse(WaveformDrawWorker.pageWorkName("a.ogg") == WaveformDrawWorker.pageWorkName("b.ogg"))
    }
}
