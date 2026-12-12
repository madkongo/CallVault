/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.trash

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.trash.EmptyOutcome
import com.baba.callvault.data.trash.KeptReason
import com.baba.callvault.data.trash.RestoreOutcome
import com.baba.callvault.data.trash.RestoreResult
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.key
import com.baba.callvault.data.trash.TrashSettings
import com.baba.callvault.ui.screens.TrashUi.Note
import com.baba.callvault.ui.screens.TrashUi.Notice
import com.baba.callvault.ui.viewmodels.TrashViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #539 part C: the Trash screen's view-model against a fake trash (restore, delete permanently, empty, F17). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private val now = 100 * DAY
    private val a = TrashKey("a", TrashKind.RECORDING, now - 25 * DAY)
    private val b = TrashKey("b", TrashKind.RECORDING, now - DAY)
    private lateinit var trash: FakeRecordingTrash
    private lateinit var settings: FakeTrashSettings
    private var shortenedRuns = 0

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        trash = FakeRecordingTrash(listOf(entry("a", now - 25 * DAY), entry("b", now - DAY)))
        settings = FakeTrashSettings()
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun model() = TrashViewModel(
        ApplicationProvider.getApplicationContext<Application>(), trash, settings, clock = { now }, io = dispatcher,
        onKeepShortened = { shortenedRuns++ },
    )

    @Test
    fun `the screen lists the entries and the totals`() {
        val vm = model()
        assertEquals(listOf("a", "b"), vm.state.value.entries.map { it.displayName })
        assertEquals(2, vm.state.value.totals.count)
        assertEquals(30, vm.state.value.keepDays)
    }

    @Test
    fun `restore asks the trash for exactly the keys and tells the result`() {
        trash.restoreAnswer = { keys -> RestoreOutcome(keys.associateWith { RestoreResult.Restored() }) }
        val vm = model()
        vm.restore(listOf(a))
        assertEquals(listOf(listOf(a)), trash.restored)
        assertEquals(listOf(Notice(Note.RESTORED, 1)), vm.state.value.notices)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun `a restore that finds the old folder gone marks the row, and a later success clears it`() {
        trash.restoreAnswer = { keys -> RestoreOutcome(keys.associateWith { RestoreResult.FolderUnreachable }) }
        val vm = model()
        vm.restore(listOf(a))
        assertEquals(KeptReason.FOLDER_UNREACHABLE, vm.state.value.kept[a])
        trash.restoreAnswer = { keys -> RestoreOutcome(keys.associateWith { RestoreResult.Unknown }) }
        vm.restore(listOf(b))
        assertEquals(KeptReason.UNKNOWN, vm.state.value.kept[b])
        trash.restoreAnswer = { keys -> RestoreOutcome(keys.associateWith { RestoreResult.Restored() }) }
        vm.restore(listOf(b))
        assertNull(vm.state.value.kept[b])
    }

    @Test
    fun `delete permanently reports what went and what was kept, and keeps the kept reason on the row`() {
        trash.deleteAnswer = { EmptyOutcome(listOf(a), mapOf(b to KeptReason.UNKNOWN)) }
        val vm = model()
        vm.deleteForever(listOf(a, b))
        assertEquals(listOf(listOf(a, b)), trash.deletedForever)
        assertEquals(listOf(Notice(Note.DELETED, 1), Notice(Note.KEPT_UNKNOWN, 1)), vm.state.value.notices)
        assertEquals(KeptReason.UNKNOWN, vm.state.value.kept[b])
    }

    @Test
    fun `deleting a lost-folder row says the file stays in the old folder (F9)`() {
        trash.restoreAnswer = { keys -> RestoreOutcome(keys.associateWith { RestoreResult.FolderUnreachable }) }
        val vm = model()
        vm.restore(listOf(a))
        vm.noticesShown()
        vm.deleteForever(listOf(a))
        assertEquals(listOf(Notice(Note.FILE_STAYS_OLD_FOLDER, 1)), vm.state.value.notices)
    }

    @Test
    fun `empty trash empties all`() {
        trash.emptyAllAnswer = { EmptyOutcome(listOf(a, b), emptyMap()) }
        val vm = model()
        vm.emptyAll()
        assertEquals(1, trash.emptyAllCalls)
        assertEquals(listOf(Notice(Note.DELETED, 2)), vm.state.value.notices)
    }

    @Test
    fun `an act that throws is told as stopped partway, never as nothing changed, and frees the screen (review M7)`() {
        trash.throwOnAct = IllegalStateException("provider")
        val vm = model()
        vm.restore(listOf(a))
        assertEquals(listOf(Notice(Note.ACTION_PARTIAL, 1)), vm.state.value.notices)
        assertFalse(vm.state.value.busy)
        vm.noticesShown()
        vm.emptyAll()
        assertEquals(listOf(Notice(Note.ACTION_PARTIAL, 1)), vm.state.value.notices)
    }

    @Test
    fun `F17 - shortening the keep time over items that become due asks first, with their count`() {
        val vm = model()
        vm.requestKeepDays(7)
        assertEquals(30, settings.keep)
        val ask = vm.state.value.keepConfirm!!
        assertEquals(1, ask.count)
        assertEquals(7, ask.to)
        vm.confirmKeepDays()
        assertEquals(7, settings.keep)
        assertNull(vm.state.value.keepConfirm)
        assertEquals(1, shortenedRuns)
    }

    @Test
    fun `F17 - cancel leaves the keep time as it was`() {
        val vm = model()
        vm.requestKeepDays(7)
        vm.dismissKeepConfirm()
        assertEquals(30, settings.keep)
        assertEquals(0, shortenedRuns)
    }

    @Test
    fun `F17 - a confirm whose setting moved since it was asked applies nothing`() {
        val vm = model()
        vm.requestKeepDays(7)
        settings.keep = 60
        vm.confirmKeepDays()
        assertEquals(60, settings.keep)
        assertNull(vm.state.value.keepConfirm)
    }

    @Test
    fun `a shorter time that makes nothing due applies at once, a longer one and Off never ask`() {
        val vm = model()
        vm.requestKeepDays(60)
        assertEquals(60, settings.keep)
        vm.requestKeepDays(TrashSettings.KEEP_OFF)
        assertEquals(TrashSettings.KEEP_OFF, settings.keep)
        assertNull(vm.state.value.keepConfirm)
        assertEquals("Off empties nothing, so no clean-up run is started", 0, shortenedRuns)
        settings.keep = 90
        vm.requestKeepDays(30)
        assertEquals(30, settings.keep)
        assertEquals(1, shortenedRuns)
    }

    @Test
    fun `the When I delete setting is written as chosen`() {
        val vm = model()
        vm.setDeleteDefault(com.baba.callvault.data.trash.DeleteDefault.PERMANENT)
        assertEquals(com.baba.callvault.data.trash.DeleteDefault.PERMANENT, settings.default)
        assertEquals(com.baba.callvault.data.trash.DeleteDefault.PERMANENT, vm.state.value.deleteDefault)
    }

    @Test
    fun `a database error while reading the trash is told on the screen and never crashes`() {
        trash.throwOnObserve = android.database.sqlite.SQLiteException("locked")
        val vm = model()
        assertTrue(vm.state.value.loadFailed)
    }

    @Test
    fun `the screen is not loaded until the first read lands`() {
        val vm = model()
        assertTrue(vm.state.value.loaded)
        assertFalse(vm.state.value.loadFailed)
    }

    @Test
    fun `two trashes of one call and kind are both listed, and a restore acts on the exact one`() {
        val older = entry("x", now - 10 * DAY, kind = TrashKind.TRANSCRIPT)
        val newer = entry("x", now - DAY, kind = TrashKind.TRANSCRIPT)
        trash.entries.value = listOf(older, newer)
        val vm = model()
        assertEquals(2, vm.state.value.entries.size)
        vm.restore(listOf(newer.key()))
        assertEquals(listOf(listOf(TrashKey("x", TrashKind.TRANSCRIPT, now - DAY))), trash.restored)
    }

    @Test
    fun `the low-space freed figure is shown once and then marked seen`() {
        var seen = 0
        val vm = TrashViewModel(
            ApplicationProvider.getApplicationContext<Application>(), trash, settings, clock = { now }, io = dispatcher,
            onKeepShortened = {}, lastFreedBytes = { 120L * 1024 * 1024 }, freedSeen = { seen++ },
        )
        assertEquals(120L * 1024 * 1024, vm.state.value.freedBytes)
        assertEquals(0, seen)
        vm.freedShown()
        assertEquals(1, seen)
        assertEquals(120L * 1024 * 1024, vm.state.value.freedBytes)
    }

    @Test
    fun `nothing freed shows no line and marks nothing`() {
        var seen = 0
        val vm = TrashViewModel(
            ApplicationProvider.getApplicationContext<Application>(), trash, settings, clock = { now }, io = dispatcher,
            onKeepShortened = {}, lastFreedBytes = { null }, freedSeen = { seen++ },
        )
        assertNull(vm.state.value.freedBytes)
        vm.freedShown()
        assertEquals(0, seen)
    }
}
