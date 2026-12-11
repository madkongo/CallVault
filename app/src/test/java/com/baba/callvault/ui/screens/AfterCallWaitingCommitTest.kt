/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.services.recording.aftercall.AfterCallDecisions
import com.baba.callvault.services.recording.aftercall.AfterCallNotifier
import com.baba.callvault.testing.IsolatedWorkManagerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Round 2, H2: until a Delete is committed the waiting list still shows the row and its question notification is still there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallWaitingCommitTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val a = "20261106_101500_in_0501234567.ogg"
    private val b = "20261106_111500_out_0507654321.ogg"

    @Before
    fun setUp() {
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
    }

    @After
    fun tearDown() {
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
    }

    private fun hold(name: String) =
        AfterCallDecisions.hold(context, name, "content://test/tree/doc/document/$name".toUri(), "audio/ogg", isVoip = false)!!

    @Test
    fun `rows and notifications stay until a Delete is committed, and a commit touches only the committed names`() {
        val heldA = hold(a)
        val heldB = hold(b)
        AfterCallNotifier.postQuestion(context, heldA)
        AfterCallNotifier.postQuestion(context, heldB)
        val nm = shadowOf(context.getSystemService(NotificationManager::class.java))

        // the user tapped Delete on a: the list only marks it (WaitingListModel), so the store and the shade are unchanged
        assertEquals(listOf(a, b), readRows(context).map { it.name })
        assertNotNull(nm.getNotification(heldA.notificationId))

        commitDeletes(context, listOf(a))

        assertEquals("a committed delete leaves the list", listOf(b), readRows(context).map { it.name })
        assertNull("its question is cancelled only now", nm.getNotification(heldA.notificationId))
        assertNotNull("the other call's question is untouched", nm.getNotification(heldB.notificationId))
    }
}
