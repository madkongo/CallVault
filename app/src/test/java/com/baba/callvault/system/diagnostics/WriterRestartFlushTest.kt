/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.AppLogger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

/**
 * G12-A1, reviews R2-M4 and R2-M5 (design §2.1, §9): one task that throws an Error kills nothing; a writer thread that dies
 * anyway is replaced for the next post, whose first line says so; and the crash handler writes what was still queued.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WriterRestartFlushTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val written: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val sink = AlwaysOnWriter.Sink { _, line -> written += line }

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    @After
    fun tearDown() {
        AlwaysOnWriter.resetForTest()
        File(app.filesDir, "usb_debugging_events.txt").delete()
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!cond() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(what, cond())
    }

    @Test
    fun `a task throwing an Error is caught and the thread goes on`() {
        val restartsBefore = AlwaysOnWriter.restartCount
        AlwaysOnWriter.post(1L, { _, _ -> throw OutOfMemoryError("test") }, "bad")
        AlwaysOnWriter.post(2L, sink, "after the bad one")
        waitFor("the next line was written by the writer") { written.contains("after the bad one") }
        assertEquals("no restart", restartsBefore, AlwaysOnWriter.restartCount)
    }

    @Test
    fun `a killed writer thread is restarted by the next post, with a restart line first`() {
        val restartsBefore = AlwaysOnWriter.restartCount
        AlwaysOnWriter.killNextDrainForTest = true
        AlwaysOnWriter.post(1L, sink, "queued at the death")
        waitFor("a new writer thread started") { AlwaysOnWriter.restartCount > restartsBefore }
        AlwaysOnWriter.post(2L, sink, "next post")
        AlwaysOnWriter.flush()
        val restart = written.indexOfFirst { Regex("""^always-on writer restarted \(\d+ since start, cause WriterKilledForTest\)$""").matches(it) }
        assertTrue(written.toString(), restart >= 0)
        assertTrue("the restart line comes first", restart < written.indexOf("queued at the death"))
        assertTrue(written.contains("next post"))
        // Round 2 (Kotlin LOW1): the death is in the always-on crash journal too.
        UsbDebuggingEvents.record(app, "sets the writer's context")
        AlwaysOnWriter.flush()
        val before = AlwaysOnWriter.restartCount
        AlwaysOnWriter.killNextDrainForTest = true
        // A drain already under way may not see the flag; each post schedules the next one, which does.
        waitFor("replaced again") {
            AlwaysOnWriter.post(3L, sink, "after a second death")
            AlwaysOnWriter.restartCount > before
        }
        waitFor("the crash journal holds the writer's death") {
            CrashJournal.readForReport(app).orEmpty().let { it.contains("WriterKilledForTest") && it.contains(AlwaysOnWriter.THREAD_NAME) }
        }
        CrashJournal.clear(app)
    }

    @Test
    fun `the crash flush gives up on a held file lock at its deadline and leaves the line to the writer`() {
        val lock = UsbDebuggingEvents.fileLockForTest
        val held = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.CountDownLatch(1)
        val holding = java.util.concurrent.atomic.AtomicBoolean(true)
        val holder = Thread {
            lock.lock()
            try {
                held.countDown()
                done.await(10, java.util.concurrent.TimeUnit.SECONDS)   // a hang guard, not a timing claim
                holding.set(false)
            } finally {
                lock.unlock()
            }
        }.apply { start() }
        held.await()
        AlwaysOnWriter.holdForTest = true
        UsbDebuggingEvents.record(app, "queued behind a held lock")   // the main looper: posted
        val emptied = AlwaysOnWriter.flushSync(100)
        val returnedWhileHeld = holding.get()
        done.countDown()
        holder.join()
        assertTrue("the flush did not wait past its deadline", returnedWhileHeld)
        assertTrue("the line is still queued, not lost", !emptied)
        AlwaysOnWriter.holdForTest = false
        assertTrue(UsbDebuggingEvents.readForReport(app).orEmpty().contains("queued behind a held lock"))
    }

    @Test
    fun `lines posted on main just before a crash are in the file after the crash handler`() {
        AlwaysOnWriter.holdForTest = true   // the writer does not get to it: only the crash handler's flush can
        AlwaysOnWriter.post(System.currentTimeMillis(), { at, line -> UsbDebuggingEvents.record(app, line, at) }, "call start line queued at the crash")
        // The handler AppLogger.init installs, run as is; nothing is forwarded, so the test JVM lives on.
        AppLogger.handleUncaught(app, Thread.currentThread(), IllegalStateException("crash"), forward = null)
        val text = File(app.filesDir, "usb_debugging_events.txt").takeIf { it.exists() }?.readText().orEmpty()
        assertTrue(text, text.contains("call start line queued at the crash"))
    }
}
