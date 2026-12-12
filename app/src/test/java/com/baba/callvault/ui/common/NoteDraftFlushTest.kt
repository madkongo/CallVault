/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.UserWrites
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.ui.screens.HomeUserWrites
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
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
import java.util.Collections

/**
 * #268, N2-043 (G11-A §2.1): the last words of a note survive a recreation. Both note doors (the playback page and the
 * reading view) use [HomeUserWrites.noteSaver]; before G11-A each was `transcriptScope.launch { saveNote }`, and the
 * composition's scope is cancelled in the same disposal that flushes, so the save never ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NoteDraftFlushTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val written: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val originalWriter = UserWrites.noteRowWriter
    private val originalSidecar = UserWrites.sidecarRefresher
    private val originalReads = UserWrites.reads

    @Before
    fun setUp() {
        UserWrites.noteRowWriter = { _, name, text -> written += "$name=$text" }
        UserWrites.sidecarRefresher = { _, _ -> }
        UserWrites.reads = UserWrites.Reads({ _, _ -> true }, { _, _ -> true }, { null })
    }

    @After
    fun tearDown() {
        UserWrites.noteRowWriter = originalWriter
        UserWrites.sidecarRefresher = originalSidecar
        UserWrites.reads = originalReads
    }

    @Test
    fun `flush after the composition scope is cancelled still saves`() = runBlocking {
        val composition = CoroutineScope(Job())
        val draft = NoteDraft("", composition, NoteDraft.DEBOUNCE_MS, HomeUserWrites.noteSaver(context, "rot.ogg", null))
        draft.edit("typed within 600 ms of a rotation")
        composition.cancel() // the disposal cancels the scope...
        draft.flush() // ...and flushes in the same pass
        UserWrites.barrier(context).await()
        assertEquals(listOf("rot.ogg=typed within 600 ms of a rotation"), written.toList())
    }

    @Test
    fun `L7 - an older echo after a newer enqueue does not revert the field`() {
        var now = 0L
        val draft = NoteDraft("", CoroutineScope(Job()), NoteDraft.DEBOUNCE_MS, save = {}, clock = { now })
        draft.edit("first"); draft.flush()
        draft.edit("first and second"); draft.flush()
        draft.stored("first") // the older save's echo lands late
        assertEquals("first and second", draft.text)
        draft.stored("first and second") // its own echo
        draft.stored("from a merge") // idle adoption resumes
        assertEquals("from a merge", draft.text)
    }

    @Test
    fun `r2 - after a failed save the typed text stays, whatever the store says, until the retry lands`() {
        var now = 0L
        val draft = NoteDraft("old", CoroutineScope(Job()), NoteDraft.DEBOUNCE_MS, save = {}, clock = { now })
        draft.edit("new words"); draft.flush()
        draft.saveFailed(true)
        now += NoteDraft.ECHO_WAIT_MS * 2
        draft.stored("old")
        assertEquals("new words", draft.text)
        assertTrue(draft.retrying)
        draft.saveFailed(false)
        draft.stored("new words")
        assertEquals("new words", draft.text)
    }

    @Test
    fun `L7 - after the wait an unechoed save no longer blocks the store`() {
        var now = 0L
        val draft = NoteDraft("", CoroutineScope(Job()), NoteDraft.DEBOUNCE_MS, save = {}, clock = { now })
        draft.edit("dropped write"); draft.flush()
        draft.stored("older")
        assertEquals("dropped write", draft.text)
        now += NoteDraft.ECHO_WAIT_MS
        draft.stored("from a merge")
        assertEquals("from a merge", draft.text)
    }
}
