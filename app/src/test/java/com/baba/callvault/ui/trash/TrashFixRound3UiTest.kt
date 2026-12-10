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
import com.baba.callvault.R
import com.baba.callvault.data.transcripts.db.TrashKind
import com.baba.callvault.data.transcripts.db.TrashState
import com.baba.callvault.data.trash.EmptyOutcome
import com.baba.callvault.data.trash.KeptReason
import com.baba.callvault.data.trash.RestoreResult
import com.baba.callvault.data.trash.TrashKey
import com.baba.callvault.data.trash.TrashUndo
import com.baba.callvault.ui.common.RecordingLabel
import com.baba.callvault.ui.screens.TrashUi
import com.baba.callvault.ui.screens.TrashUi.Note
import com.baba.callvault.ui.screens.TrashUi.Notice
import com.baba.callvault.ui.theme.DarkColors
import com.baba.callvault.ui.theme.LightColors
import com.baba.callvault.ui.theme.Teal
import com.baba.callvault.ui.theme.TealOnLight
import com.baba.callvault.ui.viewmodels.TrashViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Review fixes (rv-trash-integrated-sf M1, M2, M7, H1's wording) and the coordinator's OP9 findings (a)-(e) on the Trash screen. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashFixRound3UiTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val dispatcher = UnconfinedTestDispatcher()
    private val now = 100 * DAY
    private val call = "20261122_114151.986+0200_in_0501234567.ogg"

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `(a) a snackbar's Undo is the brand teal in both themes, never M3's purple`() {
        assertEquals(TealOnLight, DarkColors.inversePrimary)
        assertEquals(Teal, LightColors.inversePrimary)
    }

    @Test
    fun `(b) a row's duration reads like the Recordings list, not like a clock time`() {
        assertEquals("0:35", TrashUi.durationText(35_000L))
        assertEquals("1:02:03", TrashUi.durationText(3_723_000L))
        assertEquals(null, TrashUi.durationText(0L))
        assertEquals(null, TrashUi.durationText(null))
    }

    @Test
    fun `(c) Empty trash is off when there is nothing to empty`() {
        val settled = entry("a", now)
        assertFalse("empty trash", TrashUi.canEmpty(loaded = true, loadFailed = false, busy = false, entries = emptyList()))
        assertFalse("not read yet", TrashUi.canEmpty(loaded = false, loadFailed = false, busy = false, entries = listOf(settled)))
        assertFalse("unreadable", TrashUi.canEmpty(loaded = true, loadFailed = true, busy = false, entries = emptyList()))
        assertFalse("an act runs", TrashUi.canEmpty(loaded = true, loadFailed = false, busy = true, entries = listOf(settled)))
        assertFalse("only entries mid-step", TrashUi.canEmpty(true, false, false, listOf(entry("a", now, state = TrashState.EMPTYING))))
        assertTrue(TrashUi.canEmpty(loaded = true, loadFailed = false, busy = false, entries = listOf(settled)))
    }

    @Test
    fun `(d) a transcript-only row is titled by the contact, as the Recordings rows are, never by the raw file name`() {
        val text = entry(call, now, kind = TrashKind.TRANSCRIPT).copy(label = null)
        val vm = TrashViewModel(
            app, FakeRecordingTrash(listOf(text)), FakeTrashSettings(), clock = { now }, io = dispatcher, onKeepShortened = {},
            lastFreedBytes = { null }, freedSeen = {}, labelFor = { if (it == call) "Alice" else it },
        )

        assertEquals("Alice", TrashUi.titleOf(text, vm.state.value.labels))
        assertEquals("a stored label wins", "Bob", TrashUi.titleOf(text.copy(label = "Bob"), emptyMap()).filter { it.isLetter() })
        assertEquals("nothing resolved: the file's own label", RecordingLabel.forName(call), TrashUi.titleOf(text, emptyMap()))
    }

    @Test
    fun `(e) the delete dialogs say them for more than one call`() {
        val res = app.resources
        for (confirm in listOf(true, false)) {
            assertTrue(res.getQuantityString(TrashUi.keepLine(2, confirm), 30, 30).contains("them"))
            val one = res.getQuantityString(TrashUi.keepLine(1, confirm), 30, 30)
            assertTrue(one.contains(" it ") && !one.contains("them"))
        }
    }

    @Test
    fun `H1 and M2 are told as what is true`() {
        val k = TrashKey("a", TrashKind.RECORDING, now)
        assertEquals(listOf(Notice(Note.KEPT_FINISHING, 1)), TrashUi.emptyNotices(EmptyOutcome(emptyList(), mapOf(k to KeptReason.FINISHING)), emptySet()))
        assertEquals(listOf(Notice(Note.FILES_GONE, 1)), TrashUi.restoreNotices(mapOf(k to RestoreResult.FilesGone)))
        assertTrue(app.getString(R.string.trash_kept_finishing).contains("deleted"))
    }

    @Test
    fun `M1 an Undo that brought back fewer than asked is told`() {
        assertFalse(TrashUndo.fellShort(restored = 2, keys = 2, unmatched = 0))
        assertTrue(TrashUndo.fellShort(restored = 1, keys = 2, unmatched = 0))
        assertTrue("a name with no key stays in the trash", TrashUndo.fellShort(restored = 1, keys = 1, unmatched = 1))
    }
}
