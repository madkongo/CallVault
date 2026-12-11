/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.CatalogSeed
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.trash.DeleteChoice
import com.baba.callvault.data.trash.RestoreResult
import com.baba.callvault.data.trash.RouteFakeSettings
import com.baba.callvault.data.trash.RouteFakeTrash
import com.baba.callvault.data.trash.TrashDeleteRouter
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashOutcome
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.testing.ViewModelScopes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * #539 part B through the real [HomeViewModel]: the dialog's choice reaches the router, a trash shows its snackbar, Undo restores the
 * names just trashed, and Retry repeats the FIRST tap's choice (U6): a trash retry moves the survivors, it never deletes them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeViewModelTrashTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManager = IsolatedWorkManagerRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val name = "20261210_101500_in_0501234567.ogg"
    private val phone = "content://test/tree/r/document/$name".toUri()
    private val drive = "content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3D9".toUri()
    private val item = RecordingItem(phone, name, 100L, 1L, null, null, null, number = null)
    private val trash = RouteFakeTrash()
    private val wholeDeletes = mutableListOf<List<String>>()
    private val copyDeletes = mutableListOf<List<Uri>>()
    private var vm: HomeViewModel? = null

    @Before
    fun setUp() {
        workManager.start(androidx.work.Configuration.Builder().setExecutor { }.build())
        Dispatchers.setMain(Dispatchers.Unconfined)
        runBlocking { CatalogSeed.write(RecordingDatabase.get(app), CatalogSeed.State.DONE) }
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(
            settings = { RouteFakeSettings() },
            trash = { trash },
            deleteWhole = { _, items, _ -> wholeDeletes += items.map { it.displayName }; RecordingDeleter.DeleteOutcome(true, emptyList()) },
            deleteCopies = { _, uris, _, _ -> copyDeletes += uris; RecordingDeleter.DeleteOutcome(true, emptyList()) },
            nameOfCopy = { _, _ -> name },
            isDriveCopy = { _, uri -> uri == drive },
            cancelCopy = { _, _ -> false },
            withdrawHeld = { _, _ -> 0 },
            recordingKeys = { _, n -> trash.keysOf(n) },
        )
    }

    @After
    fun tearDown() {
        ViewModelScopes.end(vm) // joined, not just cancelled: an IO block still running would resume on Main during the next setMain
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams.APP
        Dispatchers.resetMain()
    }

    private fun newVm() = HomeViewModel(app).also { vm = it }

    private fun until(cond: () -> Boolean) = runBlocking {
        withTimeout(30_000) { while (true) { ShadowLooper.idleMainLooper(); if (cond()) return@withTimeout; delay(20) } }
    }

    @Test
    fun `a Move to trash tap trashes the call and shows the snackbar`() {
        val vm = newVm()

        vm.deleteRecording(item, DeleteChoice.TRASH)

        until { vm.trashSnack.value != null }
        assertEquals(listOf(listOf(name)), trash.trashCalls)
        assertEquals(HomeViewModel.TrashSnack(listOf(name), 0), vm.trashSnack.value)
        assertTrue("today's delete never ran", wholeDeletes.isEmpty())
    }

    @Test
    fun `a Delete permanently tap is today's delete, with no snackbar`() {
        val vm = newVm()

        vm.deleteRecordings(listOf(item), DeleteChoice.PERMANENT)

        until { wholeDeletes.isNotEmpty() }
        assertTrue(trash.trashCalls.isEmpty())
        assertNull(vm.trashSnack.value)
    }

    @Test
    fun `Undo restores exactly the entry just trashed, never an older trash of the same name, and clears the snackbar`() {
        val older = TrashKey(name, TrashKind.RECORDING, 5L) // an earlier recording of the same name, trashed before
        trash.keys += older
        val vm = newVm()
        vm.deleteRecording(item, DeleteChoice.TRASH)
        until { vm.trashSnack.value != null }

        vm.undoTrash(vm.trashSnack.value!!.names)

        until { trash.restoreCalls.isNotEmpty() }
        assertEquals(listOf(trash.keysOf(name) - older), trash.restoreCalls)
        assertEquals(1, trash.restoreCalls.single().size)
        assertNull(vm.trashSnack.value)
    }

    @Test
    fun `an Undo that cannot restore leaves the call in the trash and changes nothing else`() {
        trash.restoreAnswer = { RestoreResult.NameTaken }
        val vm = newVm()
        vm.deleteRecording(item, DeleteChoice.TRASH)
        until { vm.trashSnack.value != null }

        vm.undoTrash(listOf(name))

        until { trash.restoreCalls.isNotEmpty() }
        assertTrue(copyDeletes.isEmpty() && wholeDeletes.isEmpty())
        // Review M1: the snackbar is gone by now; the user is told the call is still in the trash.
        until { org.robolectric.shadows.ShadowToast.getTextOfLatestToast() == app.getString(com.baba.callvault.R.string.trash_undo_failed) }
    }

    @Test
    fun `an Undo for a name this screen did not trash restores nothing`() = runBlocking {
        trash.keys += TrashKey(name, TrashKind.RECORDING, 5L)
        val vm = newVm()

        vm.undoTrash(listOf(name))
        delay(200); ShadowLooper.idleMainLooper()

        assertTrue("never the newest entry of the name", trash.restoreCalls.isEmpty())
    }

    @Test
    fun `Retry after a partial trash moves the survivor to the trash and never deletes it`() {
        trash.answer = { TrashOutcome(emptyList(), emptyList(), listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DRIVE, drive, unknown = true)), false) }
        val vm = newVm()
        vm.deleteRecording(item, DeleteChoice.TRASH)
        until { vm.deleteOutcome.value != null }
        trash.answer = { names -> TrashOutcome(names, emptyList(), emptyList(), false) }

        vm.retryDelete()

        until { trash.copiesCalls.isNotEmpty() }
        assertEquals(listOf(RouteFakeTrash.CopiesCall(name, listOf(drive), hidesName = true)), trash.copiesCalls)
        assertTrue("a trash retry never deletes", copyDeletes.isEmpty())
    }

    @Test
    fun `Retry after a permanent delete still deletes`() {
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(
            settings = { RouteFakeSettings() }, trash = { trash },
            deleteWhole = { _, _, _ -> RecordingDeleter.DeleteOutcome(false, listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DRIVE, drive))) },
            cancelCopy = { _, _ -> false }, withdrawHeld = { _, _ -> 0 }, recordingKeys = { _, n -> trash.keysOf(n) },
        )
        val vm = newVm()
        vm.deleteRecording(item, DeleteChoice.PERMANENT)
        until { vm.deleteOutcome.value != null }

        // The real deleter runs for the permanent retry (no such document here): the point is that the trash is never asked.
        vm.retryDelete()

        until { vm.uiState.value.deletingUris.isEmpty() }
        assertTrue(trash.copiesCalls.isEmpty())
    }
}
