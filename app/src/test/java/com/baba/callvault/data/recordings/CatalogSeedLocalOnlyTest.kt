/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.NetworkType
import androidx.work.WorkManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 2.5.2 item 7, row 93 (BabApps #528, R3-L1): a catalog seed queued under CONNECTED (Both or Drive mode) stops waiting for a network
 * when the user switches to device-only. The run itself is unchanged; only the queued request is replaced by one with no constraint.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CatalogSeedLocalOnlyTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val db get() = RecordingDatabase.get(context)

    @Before
    fun setUp() {
        workManagerRule.start(IsolatedWorkManagerRule.synchronousConfiguration())
        listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP, CatalogSeed.KEY_TRIES).forEach { k -> runBlocking { db.catalogMetaDao().delete(k) } }
        prefs.setRecordingFolderUri("content://seed.test/tree/dev".toUri())
        prefs.setDriveFolderUri("content://seed.test/tree/drive".toUri())
        prefs.setStorageTarget(StorageTarget.BOTH)
        // The folders read fine and are empty: a run that happens ends DONE.
        CatalogSeedWorker.planOverride = { SeedPlan(emptyList(), emptyList()) }
    }

    @After
    fun tearDown() {
        CatalogSeedWorker.planOverride = null
        prefs.setStorageTarget(StorageTarget.LOCAL)
        prefs.setDriveFolderUri(null)
        runBlocking { listOf(CatalogSeed.KEY, CatalogSeed.KEY_ATTEMPTED, CatalogSeed.KEY_GAVE_UP, CatalogSeed.KEY_TRIES).forEach { db.catalogMetaDao().delete(it) } }
        CatalogSeed.resetForTest()
    }

    private fun infos() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(CatalogSeedWorker.WORK_NAME).get()

    @Test
    fun `a seed queued under a network constraint is REPLACED by one with no constraint once the target is device-only`() = runBlocking {
        CatalogSeedWorker.enqueue(context) // BOTH: waits for a network the test never provides
        val queued = infos().single()
        assertEquals(WorkInfo.State.ENQUEUED, queued.state)
        assertEquals(NetworkType.CONNECTED, queued.constraints.requiredNetworkType)

        prefs.setStorageTarget(StorageTarget.LOCAL)
        CatalogSeedWorker.releaseNetworkWaitIfNone(context)

        // A new request (new id) took its place; it has no constraint, so WorkManager started it at once.
        val after = infos().single { it.id != queued.id }
        assertEquals(NetworkType.NOT_REQUIRED, after.constraints.requiredNetworkType)
        assertTrue("it no longer waits for a network: ${after.state}", after.state != WorkInfo.State.ENQUEUED)
        assertTrue("the old request is gone from the queue", infos().none { it.id == queued.id && it.state == WorkInfo.State.ENQUEUED })
        val log = com.baba.callvault.integrations.adb.UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("no longer waits for a network"))
    }

    @Test
    fun `removing the Drive folder while the target stays Both releases the queued seed too`() = runBlocking {
        CatalogSeedWorker.enqueue(context)
        val queued = infos().single()

        prefs.setDriveFolderUri(null) // the folder-paused card's removal: target still BOTH, but no network is needed any more
        CatalogSeedWorker.releaseNetworkWaitIfNone(context)

        val after = infos().single { it.id != queued.id }
        assertEquals(NetworkType.NOT_REQUIRED, after.constraints.requiredNetworkType)
    }

    @Test
    fun `with Drive still in use the queued seed keeps waiting for its network`() = runBlocking {
        CatalogSeedWorker.enqueue(context)
        val queued = infos().single()

        CatalogSeedWorker.releaseNetworkWaitIfNone(context)

        assertEquals("untouched: same request, still queued", listOf(queued.id to WorkInfo.State.ENQUEUED), infos().map { it.id to it.state })
    }

    @Test
    fun `device-only with no queued seed enqueues nothing`() = runBlocking {
        prefs.setStorageTarget(StorageTarget.LOCAL)

        CatalogSeedWorker.releaseNetworkWaitIfNone(context)

        assertTrue(infos().isEmpty())
    }

    @Test
    fun `a seed already queued with no constraint is not replaced on every call`() = runBlocking {
        prefs.setStorageTarget(StorageTarget.LOCAL)
        CatalogSeedWorker.enqueue(context) // no constraint: the synchronous driver runs it at once
        val before = infos().map { it.id }

        CatalogSeedWorker.releaseNetworkWaitIfNone(context)

        assertEquals(before, infos().map { it.id })
    }
}
