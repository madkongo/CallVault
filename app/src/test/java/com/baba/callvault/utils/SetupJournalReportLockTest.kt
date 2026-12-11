/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BabApps #484 W (journal race investigation, 2026-11-28): a report read must take the SAME lock as record/seal/reopen, so it can
 * never end on a half-written line. Held under the journal's own lock, [SetupJournal.readForReport] and [SetupJournal.sizeBytes]
 * wait; released, they finish. (No timing assertion: "did not finish while held" is checked with a latch the reader sets only
 * after its call returns.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupJournalReportLockTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun fresh() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After fun clean() {
        File(app.filesDir, "setup-journal.log").delete()
    }

    private fun journalLock(): Any = SetupJournal::class.java.getDeclaredField("lock").also { it.isAccessible = true }.get(SetupJournal)!!

    /**
     * Deterministic, no wall-clock threshold: this thread holds the journal's lock; reader thread B starts the read. B's own state
     * is the probe: it must reach BLOCKED (on the lock) before its read returns. If the read does not take the lock it returns
     * (or ends) instead, and this fails. Then the lock is released and the read must return (a generous 10 s bound).
     */
    private fun <T> blockedWhileLocked(read: () -> T): T {
        val aboutToRead = CountDownLatch(1)
        val returned = CountDownLatch(1)
        var value: Result<T>? = null
        val reader = Thread({
            aboutToRead.countDown()
            value = runCatching(read)
            returned.countDown()
        }, "journal-report-reader")
        synchronized(journalLock()) {
            reader.start()
            assertTrue(aboutToRead.await(10, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (reader.state != Thread.State.BLOCKED && returned.count > 0 && System.nanoTime() < deadline) Thread.yield()
            assertEquals("the read must wait for the journal's lock", Thread.State.BLOCKED, reader.state)
            assertEquals("the read returned while the lock was held", 1L, returned.count)
        }
        assertTrue("the read returns once the lock is free", returned.await(10, TimeUnit.SECONDS))
        return value!!.getOrThrow()
    }

    @Test
    fun readForReportWaitsForTheJournalsLock() {
        assertNotNull(blockedWhileLocked { SetupJournal.readForReport() })
    }

    @Test
    fun sizeBytesWaitsForTheJournalsLock() {
        assertTrue(blockedWhileLocked { SetupJournal.sizeBytes() } > 0L)
    }
}
