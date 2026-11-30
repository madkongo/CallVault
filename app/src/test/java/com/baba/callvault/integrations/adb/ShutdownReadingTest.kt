/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.health.ExpectationHistory
import com.baba.callvault.data.health.ReadingKind
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** G12-A2 (design W3-G12 §3.2, §9 ShutdownReadingTest): the shutdown reading is on disk when the receiver has finished, bounded to two seconds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShutdownReadingTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_setup_health", Context.MODE_PRIVATE).edit().clear().commit()
        Settings.Global.putInt(app.contentResolver, "boot_count", 9)
        ShutdownWindow.close(app)
        // A reading the hanging test abandoned may still hold the one slot of its name: each test starts with a free one.
        BoundedCall.forgetForTest()
        // The wait ends when the commit has landed; the budget is only a ceiling, widened so a loaded machine cannot cut it short.
        ShutdownWdReceiver.readingBudgetMs = 60_000L
    }

    @After
    fun tearDown() {
        ShutdownWindow.close(app)
        ShutdownWdReceiver.readingBudgetMs = ShutdownWdReceiver.READING_BUDGET_MS
        ShutdownWdReceiver.resetReadingWriter()
    }

    @Test
    fun `the shutdown reading is committed before the receiver returns`() {
        val before = System.currentTimeMillis()
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
        // No flush and no waiting: a commit() already happened, so a fresh read of the file finds it.
        val readings = ExpectationHistory.of(app).load().readings
        val events = UsbDebuggingEvents.readForReport(app)
        val shutdown = readings.singleOrNull { it.kind == ReadingKind.SHUTDOWN }
        assertNotNull("readings=$readings events=$events", shutdown)
        shutdown!!
        assertTrue(shutdown.wallMs >= before)
        assertEquals(9, shutdown.bootCount)
    }

    @Test
    fun `a hanging reading does not hold the hook, which still saves its record, and the receiver returns by the budget`() {
        WirelessDebuggingReading.onWatchersRegistered(app)
        WdLedger.of(app).recordChange(1, WdActor.OURS, "switched on")
        val release = CountDownLatch(1)
        val hookSawReadingStillHung = AtomicBoolean(false)
        ShutdownWdReceiver.readingBudgetMs = 3_000L
        ShutdownWdReceiver.readingWriter = { _, _ -> release.await(10, TimeUnit.SECONDS); true }
        try {
            val started = System.nanoTime()
            val startedWall = System.currentTimeMillis()
            ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
            val tookMs = (System.nanoTime() - started) / 1_000_000L
            hookSawReadingStillHung.set(release.count == 1L)
            val record = ShutdownWdRecord.load(app)
            assertNotNull("the hook ran and saved its record although the reading hung", record)
            assertTrue("the hook ran at once, not after the reading's wait: ${record!!.atMs - startedWall} ms", record.atMs - startedWall < 1_500L)
            assertTrue("the reading was still hung when the hook had finished", hookSawReadingStillHung.get())
            assertTrue("the receiver waited about the budget, not for ever: $tookMs ms", tookMs < 8_000L)
            assertTrue(ExpectationHistory.of(app).load().readings.none { it.kind == ReadingKind.SHUTDOWN })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `the reading is committed even when the shared IO pool is fully busy`() {
        // A busy process at shutdown (or a test that left blocked work on Dispatchers.IO) must not cost the reading: it waits on its own thread.
        val release = CountDownLatch(1)
        val blockers = (1..IO_BLOCKERS).map { kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { release.await(30, TimeUnit.SECONDS) } }
        try {
            Thread.sleep(300) // let the blockers take every pool thread
            ShutdownWdReceiver.readingBudgetMs = 5_000L
            ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_SHUTDOWN))
            val shutdown = ExpectationHistory.of(app).load().readings.singleOrNull { it.kind == ReadingKind.SHUTDOWN }
            assertNotNull("the reading was lost while the IO pool was busy", shutdown)
        } finally {
            release.countDown()
            blockers.forEach { it.cancel() }
        }
    }

    @Test
    fun `another broadcast writes no reading`() {
        ShutdownWdReceiver().onReceive(app, Intent(Intent.ACTION_TIME_CHANGED))
        assertTrue(ExpectationHistory.of(app).load().readings.isEmpty())
    }

    private companion object {
        /** More than Dispatchers.IO's 64 threads, so none is left for the reading. */
        const val IO_BLOCKERS = 80
    }
}
