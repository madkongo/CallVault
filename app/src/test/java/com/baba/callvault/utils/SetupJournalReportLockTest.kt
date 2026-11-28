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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
    private val pool = Executors.newSingleThreadExecutor()

    @Before fun fresh() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After fun clean() {
        pool.shutdownNow()
        File(app.filesDir, "setup-journal.log").delete()
    }

    private fun journalLock(): Any = SetupJournal::class.java.getDeclaredField("lock").also { it.isAccessible = true }.get(SetupJournal)!!

    private fun <T> blockedWhileLocked(read: () -> T): T {
        val done = CountDownLatch(1)
        val result = pool.submit<T> { read().also { done.countDown() } }
        synchronized(journalLock()) {
            // The reader had its chance to run; if it takes the lock it cannot have finished.
            assertTrue("the read finished while the journal's lock was held", !done.await(300, TimeUnit.MILLISECONDS))
        }
        assertTrue("the read finishes once the lock is free", done.await(30, TimeUnit.SECONDS))
        return result.get()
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
