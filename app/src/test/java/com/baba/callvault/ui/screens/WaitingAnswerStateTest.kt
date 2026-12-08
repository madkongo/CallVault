/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Home "waiting for your answer" label (owner Q1, round 2 M4): shown for a held call, with "not backed up" when no copy is queued. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WaitingAnswerStateTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261106_101500_in_0501234567.ogg"
    private val uri = "content://test/tree/doc/document/$name".toUri()

    @Before
    fun setUp() {
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
    }

    @After
    fun tearDown() {
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
    }

    @Test
    fun `a call that is not held has no label`() {
        assertNull(WaitingAnswerState.of(context, name))
    }

    @Test
    fun `a held call with no copy queued says it is not backed up, one with a queued copy does not`() {
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)
        assertEquals(WaitingAnswer(notBackedUp = true), WaitingAnswerState.of(context, name))

        AfterCallDecisions.setDriveRouted(context, name, routed = true)
        assertEquals(WaitingAnswer(notBackedUp = false), WaitingAnswerState.of(context, name))
    }

    @Test
    fun `a call whose Delete is committed or whose timeout delete is running is no longer waiting`() {
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)
        assertNull(WaitingAnswerState.of(context, name))

        AfterCallDecisions.setDeleteRequested(context, name, requested = false)
        AfterCallDecisions.claimTimeout(context, name)
        assertNull(WaitingAnswerState.of(context, name))
    }
}
