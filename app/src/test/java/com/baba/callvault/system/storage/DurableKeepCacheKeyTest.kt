/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.SidecarCacheEntry
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #431 round 3, N5: one folder's cache pruning must not touch a SIBLING tree whose id starts the same way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DurableKeepCacheKeyTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val folder = "content://fake.docs/tree/primary%3ARec"
    private val sibling = "content://fake.docs/tree/primary%3ARec2"

    @After
    fun tearDown() {
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
    }

    @Test
    fun `pruning the cache of one tree leaves a sibling tree's rows alone`() = runBlocking {
        val io = FakeSidecarFolderIo()
        DurableKeep.ioFactory = { io }
        io.put(folder, "a.ogg", "audio")
        val dao = RecordingDatabase.get(context).sidecarCacheDao()
        // Current-format (k2:) keys: an unversioned row is deleted at every load (#690 D18), whichever tree it names.
        val siblingDoc = "${DurableKeep.CACHE_PREFIX}$sibling/document/x.json"
        dao.upsertAll(listOf(SidecarCacheEntry(siblingDoc, 5L, 5L, true, null, 0)))

        DurableKeep.load(context, Uri.parse(folder))

        assertTrue("the sibling's row is still there", dao.all().any { it.docId == siblingDoc })
        dao.deleteIds(listOf(siblingDoc))
    }
}
