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
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 round 5: the orphan STOP is WorkManager's own (the action and the component, checked against the library itself, so a
 * WorkManager bump that changes them fails here), and a send that was not queued is returned, never thrown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForegroundServiceStopTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() = ForegroundServiceStop.resetForTest()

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

    @Test
    fun the_WorkManager_version_is_the_one_whose_bytecode_was_read() {
        val module = listOf(File("."), File("app")).first { File(it, "src/main/java/com/baba/callvault").isDirectory }
        val gradle = File(module, "build.gradle.kts").readText()

        assertTrue("WorkManager changed: re-read SystemForegroundService/Dispatcher and Processor (javap) before changing this pin", gradle.contains("\"androidx.work:work-runtime-ktx:2.10.0\""))
    }

    @Test
    fun a_refused_send_is_returned_and_not_thrown() {
        ForegroundServiceStop.send = { _, _ -> throw IllegalStateException("Not allowed to start service") }
        assertTrue(ForegroundServiceStop.trySend(context) is IllegalStateException)

        ForegroundServiceStop.send = { _, _ -> throw SecurityException("no") }
        assertTrue(ForegroundServiceStop.trySend(context) is SecurityException)
    }

    @Test
    fun a_send_that_finds_no_service_counts_as_not_queued() {
        ForegroundServiceStop.resetForTest()
        val noService = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startService(service: Intent?): ComponentName? = null
        }

        assertTrue(ForegroundServiceStop.trySend(noService) is ForegroundServiceStop.NotQueued)
    }

    @Test
    fun a_send_that_was_queued_reports_nothing() {
        ForegroundServiceStop.send = { _, _ -> }
        assertNull(ForegroundServiceStop.trySend(context))
    }
}
