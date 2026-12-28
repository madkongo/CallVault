/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.impl.foreground.SystemForegroundDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576: the probe's STOP is WorkManager's own (the action and the component, checked against the library itself, so a WorkManager
 * bump that changes them fails here), and what a send did is returned (queued, refused, unknown), never thrown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundServiceStopTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() = ForegroundTestWorld.reset()

    @SuppressLint("RestrictedApi")
    @Test
    fun the_stop_intent_is_exactly_the_one_WorkManager_sends_itself() {
        val ours = ForegroundServiceStop.stopIntent(context)
        val theirs = SystemForegroundDispatcher.createStopForegroundIntent(context)

        assertEquals(theirs.action, ours.action)
        assertEquals(theirs.component, ours.component)
        assertEquals(ComponentName(context, "androidx.work.impl.foreground.SystemForegroundService"), ours.component)
    }

    @Test
    fun the_action_is_the_constant_WorkManager_dispatches_on() {
        val field = SystemForegroundDispatcher::class.java.getDeclaredField("ACTION_STOP_FOREGROUND").apply { isAccessible = true }

        assertEquals(field.get(null), ForegroundServiceStop.ACTION_STOP_FOREGROUND)
        assertEquals("ACTION_STOP_FOREGROUND", ForegroundServiceStop.ACTION_STOP_FOREGROUND)
    }

    /** T17 (D11): the resolved WorkManager is the one whose bytecode the redesign read (§8), whatever a dependency asks for. */
    @Test
    fun the_WorkManager_on_the_classpath_is_the_one_whose_bytecode_was_read() {
        val loader = androidx.work.WorkManager::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
        val found = loader.getResources("META-INF/androidx.work_work-runtime.version").toList().map { it.readText().trim() }

        assertTrue("no WorkManager version file on the test classpath", found.isNotEmpty())
        assertEquals("WorkManager changed: re-read Processor, WorkForegroundUpdater and SystemForegroundService (javap) before moving the pin", setOf("2.10.0"), found.toSet())
    }

    @Test
    fun a_refused_send_is_returned_as_refused_and_not_thrown() {
        ForegroundServiceStop.send = { _, _ -> throw IllegalStateException("Not allowed to start service") }
        assertTrue(ForegroundServiceStop.trySend(context) is ForegroundServiceStop.Sent.Refused)
    }

    @Test
    fun a_send_that_cannot_answer_is_unknown_never_refused() {
        ForegroundServiceStop.send = { _, _ -> throw SecurityException("no") }
        assertTrue(ForegroundServiceStop.trySend(context) is ForegroundServiceStop.Sent.Unknown)
    }

    @Test
    fun a_send_that_finds_no_service_counts_as_not_queued() {
        ForegroundServiceStop.resetForTest()
        val noService = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startService(service: Intent?): ComponentName? = null
        }

        val sent = ForegroundServiceStop.trySend(noService)
        assertTrue(sent is ForegroundServiceStop.Sent.Unknown && sent.failure is ForegroundServiceStop.NotQueued)
    }

    @Test
    fun a_send_that_was_queued_says_so() {
        ForegroundServiceStop.send = { _, _ -> }
        assertTrue(ForegroundServiceStop.trySend(context) === ForegroundServiceStop.Sent.Queued)
    }
}
