/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * G12-A1, review M5 (design §2.1, §9): CallEndLog.record, TransportTimeline.event and UsbDebuggingEvents.record made on the main
 * looper never take the always-on file lock (a held lock does not block them); and the trim runs on `cv-always-on`, never on
 * the appender's thread. Robolectric: the test thread is the main looper.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainThreadPostTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val file get() = File(app.filesDir, "usb_debugging_events.txt")

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        file.delete()
        AlwaysOnFile.lastTrimThreadForTest = null
    }

    @After
    fun tearDown() {
        AlwaysOnWriter.resetForTest()
        file.delete()
    }

    @Test
    fun `main-thread always-on writes return while another thread holds the file lock`() {
        assertTrue("Robolectric runs the test on the main looper", Looper.getMainLooper().isCurrentThread)
        val held = CountDownLatch(1)
        val mainDone = CountDownLatch(1)
        val holding = AtomicBoolean(true)
        val holder = Thread {
            val lock = UsbDebuggingEvents.fileLockForTest
            lock.lock()
            try {
                held.countDown()
                // A hang guard, not a timing claim: a write that waits on the lock is let go after 10 s and the test fails.
                mainDone.await(10, TimeUnit.SECONDS)
                holding.set(false)
            } finally {
                lock.unlock()
            }
        }.apply { start() }
        held.await()

        CallEndLog.record(app, "main line from CallEndLog")
        TransportTimeline.event(app, "main line from TransportTimeline")
        UsbDebuggingEvents.record(app, "main line from UsbDebuggingEvents")
        val returnedWhileHeld = holding.get()
        mainDone.countDown()
        holder.join()

        assertTrue("no main-thread write waited on the always-on lock", returnedWhileHeld)
        val text = UsbDebuggingEvents.readForReport(app).orEmpty()
        listOf("call: main line from CallEndLog", "event: main line from TransportTimeline", "main line from UsbDebuggingEvents")
            .forEach { assertTrue("$it in $text", text.contains(it)) }
    }

    @Test
    fun `a reader's flush never runs the trim - only cv-always-on does`() {
        file.writeText((1..3_000).joinToString("") { "2026-11-20 10:00:00.000 old line $it ${"x".repeat(80)}\n" })
        AlwaysOnWriter.holdForTest = true   // the trim is queued, and only a flush could reach it now
        Thread { UsbDebuggingEvents.record(app, "over the cap") }.apply { start() }.join()
        UsbDebuggingEvents.readForReport(app)
        AlwaysOnWriter.flushSync()
        assertTrue("no trim on the reader's or the crash flush's thread", AlwaysOnFile.lastTrimThreadForTest == null)
        assertTrue(file.length() > 256 * 1024)
        AlwaysOnWriter.holdForTest = false
        UsbDebuggingEvents.record(app, "wakes the writer")
        val deadline = System.nanoTime() + 10_000_000_000L
        while (file.length() > 256 * 1024 && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(AlwaysOnFile.lastTrimThreadForTest.toString(), AlwaysOnFile.lastTrimThreadForTest == AlwaysOnWriter.THREAD_NAME)
    }

    @Test
    fun `the trim runs on cv-always-on and keeps whole lines`() {
        // Over the 256 KB cap, so the next append asks for a trim.
        val old = (1..3_000).joinToString("") { "2026-11-20 10:00:00.000 old line $it ${"x".repeat(80)}\n" }
        file.writeText(old)
        val appender = Thread { UsbDebuggingEvents.record(app, "the newest line") }.apply { start() }
        appender.join()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (file.length() > 256 * 1024 && System.nanoTime() < deadline) Thread.sleep(5)

        assertTrue("trimmed under the cap: ${file.length()}", file.length() <= 256 * 1024)
        assertTrue(AlwaysOnFile.lastTrimThreadForTest.toString(), AlwaysOnFile.lastTrimThreadForTest == AlwaysOnWriter.THREAD_NAME)
        val lines = file.readLines().filter { it.isNotEmpty() }
        assertTrue("whole lines only", lines.all { Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}(?:@\d+)? """).containsMatchIn(it) })
        assertTrue(lines.last().endsWith("the newest line"))
        assertFalse(lines.any { it.contains("old line 1 ") })
    }
}
