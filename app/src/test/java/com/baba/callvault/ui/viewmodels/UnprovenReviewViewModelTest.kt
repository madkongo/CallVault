/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.UnprovenReview
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.baba.callvault.ui.viewmodels.UnprovenReviewViewModel.Stage

/** BabApps #157 round 3: "These are mine" asks first, says what happened, and never keeps ticks across a reload or a cancel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnprovenReviewViewModelTest {
    @get:Rule val isolatedDb = IsolatedDbRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val dao get() = RecordingDatabase.get(app).recordingDao()
    private val old = 1_000L // 1970: older than any retention period

    private fun found(name: String) =
        RecordingEntry(name, localUri = "content://x/$name", localSizeBytes = 100L, lastModified = old, origin = RecordingOrigin.FOUND)

    private suspend fun <T> awaited(block: suspend () -> T): T = withTimeout(20_000L) { block() }

    private fun loaded(vararg names: String): UnprovenReviewViewModel = runBlocking {
        names.forEach { dao.upsert(found(it)) }
        UnprovenReviewViewModel(app).also { vm ->
            vm.load()
            awaited { vm.items.first { it != null } }
        }
    }

    @Test
    fun `reloading the list clears the ticks`() = runBlocking<Unit> {
        val vm = loaded("a.ogg", "b.ogg")
        vm.tickAll()
        assertEquals(2, vm.ticked.value.size)

        vm.load()
        awaited { vm.items.first { it != null } }
        awaited { vm.ticked.first { it.isEmpty() } }

        assertTrue(vm.ticked.value.isEmpty())
    }

    @Test
    fun `cancel clears the ticks and returns to the list`() = runBlocking<Unit> {
        val vm = loaded("a.ogg")
        vm.tickAll()
        vm.requestConfirm()
        awaited { vm.stage.first { it is Stage.Confirming } }

        vm.cancel()

        assertTrue(vm.ticked.value.isEmpty())
        assertEquals(Stage.Listing, vm.stage.value)
    }

    @Test
    fun `asking to confirm writes nothing and shows how many ticked files retention will delete`() = runBlocking<Unit> {
        AppPreferences(app).setStorageTarget(com.baba.callvault.data.StorageTarget.LOCAL)
        AppPreferences(app).setRetentionLocalDays(30)
        AppPreferences(app).setStorageCapBytes(0L)
        val vm = loaded("a.ogg", "b.ogg")
        vm.tickAll()

        vm.requestConfirm()

        val stage = awaited { vm.stage.first { it is Stage.Confirming } } as Stage.Confirming
        assertEquals(UnprovenReview.Preview(ticked = 2, phoneCopiesOnly = 0, permanent = 2), stage.preview)
        assertEquals(false, stage.capSet)
        assertEquals("nothing is written before the second step", RecordingOrigin.FOUND, dao.findByName("a.ogg")!!.origin)
    }

    @Test
    fun `a second step that cannot be worked out is shown as unknown, so it cannot be confirmed blind`() = runBlocking<Unit> {
        val vm = loaded("a.ogg")
        vm.previewFn = { _, _ -> null }
        vm.tickAll()

        vm.requestConfirm()

        assertEquals(null, (awaited { vm.stage.first { it is Stage.Confirming } } as Stage.Confirming).preview)
        vm.confirm()
        kotlinx.coroutines.delay(300)
        assertEquals("an unknown preview cannot be confirmed", RecordingOrigin.FOUND, dao.findByName("a.ogg")!!.origin)
    }

    @Test
    fun `fewer rows marked than ticked says so, with both numbers`() = runBlocking<Unit> {
        val vm = loaded("a.ogg", "b.ogg")
        vm.tickAll()
        vm.requestConfirm()
        awaited { vm.stage.first { it is Stage.Confirming } }
        dao.upsert(found("b.ogg").copy(localSizeBytes = 555L)) // b changed meanwhile

        vm.confirm()

        assertEquals(Stage.Done(marked = 1, ticked = 2), awaited { vm.stage.first { it is Stage.Done } })
    }

    @Test
    fun `after a failed write the ticks stay bound to the files the user saw, not to a reloaded list (L2)`() = runBlocking<Unit> {
        val vm = loaded("a.ogg")
        // The write fails, and meanwhile another file takes the name at another URI.
        vm.confirmFn = { _, _ -> dao.upsert(found("a.ogg").copy(localUri = "content://x/other")); null }
        vm.tickAll()
        vm.requestConfirm()
        awaited { vm.stage.first { it is Stage.Confirming } }
        val seen = vm.items.value
        vm.confirm()
        awaited { vm.stage.first { it is Stage.Failed } }

        vm.back()
        vm.confirmFn = { c, i -> UnprovenReview.confirm(c, i) }
        vm.requestConfirm()
        awaited { vm.stage.first { it is Stage.Confirming } }
        vm.confirm()

        assertEquals(seen, vm.items.value)
        assertEquals("the replaced file is not adopted", Stage.Done(marked = 0, ticked = 1), awaited { vm.stage.first { it is Stage.Done } })
        assertEquals(RecordingOrigin.FOUND, dao.findByName("a.ogg")!!.origin)
    }

    @Test
    fun `the second step mentions the space limit only when one is set`() = runBlocking<Unit> {
        AppPreferences(app).setStorageCapBytes(5_000_000_000L)
        val vm = loaded("a.ogg")
        vm.tickAll()

        vm.requestConfirm()

        assertEquals(true, (awaited { vm.stage.first { it is Stage.Confirming } } as Stage.Confirming).capSet)
    }

    @Test
    fun `back from the second step keeps the ticks and writes nothing`() = runBlocking<Unit> {
        val vm = loaded("a.ogg")
        vm.tickAll()
        vm.requestConfirm()
        awaited { vm.stage.first { it is Stage.Confirming } }

        vm.back()

        assertEquals(Stage.Listing, vm.stage.value)
        assertEquals(setOf("a.ogg"), vm.ticked.value)
        assertEquals(RecordingOrigin.FOUND, dao.findByName("a.ogg")!!.origin)
    }

    @Test
    fun `confirming after the second step marks the files and reports how many`() = runBlocking<Unit> {
        val vm = loaded("a.ogg", "b.ogg")
        vm.tickAll()
        vm.requestConfirm()
        awaited { vm.stage.first { it is Stage.Confirming } }

        vm.confirm()

        assertEquals(Stage.Done(marked = 2, ticked = 2), awaited { vm.stage.first { it is Stage.Done } })
        assertEquals(RecordingOrigin.CONFIRMED, dao.findByName("a.ogg")!!.origin)
    }

    @Test
    fun `a failed write is reported, not closed over, and nothing is claimed done`() = runBlocking<Unit> {
        val vm = loaded("a.ogg")
        vm.confirmFn = { _, _ -> null }
        vm.tickAll()
        vm.requestConfirm()
        awaited { vm.stage.first { it is Stage.Confirming } }

        vm.confirm()

        assertEquals(Stage.Failed, awaited { vm.stage.first { it is Stage.Failed } })
    }

    @Test
    fun `confirm without the second step writes nothing`() = runBlocking<Unit> {
        val vm = loaded("a.ogg")
        vm.tickAll()

        vm.confirm()
        kotlinx.coroutines.delay(500)

        assertEquals(Stage.Listing, vm.stage.value)
        assertEquals(RecordingOrigin.FOUND, dao.findByName("a.ogg")!!.origin)
    }
}
