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
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Round 2 (Kotlin MEDIUM): the cancel of a held call's queued upload blocks on WorkManager, so it must never run under the delete lock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingDeleterHeldCancelTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261106_101500_in_0501234567.ogg"
    private val uri = "content://test/tree/doc/document/$name".toUri()
    private val realCanceller = RecordingDeleter.copyCanceller

    @Before
    fun setUp() = runBlocking {
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)
        Unit
    }

    @After
    fun tearDown() {
        RecordingDeleter.copyCanceller = realCanceller
    }

    @Test
    fun `the queued upload of a deleted held call is cancelled after the delete lock is released`() = runBlocking {
        val seen = mutableListOf<Pair<String, Boolean>>()
        RecordingDeleter.copyCanceller = { _, n -> seen += n to RecordingDeleter.isBusy }

        RecordingDeleter.deleteCopies(context, listOf(uri), recordPending = false)

        assertEquals("the audio and its details file", 2, seen.size)
        assertEquals(name, seen.first().first)
        assertFalse("the lock was still held: $seen", seen.any { it.second })
    }
}
