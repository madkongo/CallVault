/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

/**
 * BabApps #505: Android kills the app 10 s after startForegroundService() unless the service calls startForeground(). So
 * [DaemonKeepAliveService.onStartCommand] calls it before any other work, on every start path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveStartsForegroundFirstTest {

    @After
    fun tearDown() = unmockkAll()

    private fun source(): String =
        listOf("app/src/main/java", "src/main/java").map { File("$it/com/baba/callvault/services/recording/DaemonKeepAliveService.kt") }
            .first { it.exists() }.readText()

    /** The body of `onStartCommand`, found by matching braces. */
    private fun onStartCommandBody(text: String): String {
        val at = text.indexOf("override fun onStartCommand(")
        assertTrue("onStartCommand not found", at >= 0)
        val open = text.indexOf('{', at)
        var depth = 0
        for (i in open until text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}' && --depth == 0) return text.substring(open + 1, i)
        }
        error("unbalanced onStartCommand")
    }

    @Test
    fun `onStartCommand calls startForeground before any other statement`() {
        val body = onStartCommandBody(source())
        val code = body.lines().map { it.substringBefore("//").trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        val firstCall = code.indexOf("startForeground(")
        assertTrue("startForeground not found in onStartCommand", firstCall >= 0)
        val before = code.substring(0, firstCall).trim()
        assertEquals("nothing but the runCatching that wraps startForeground may come first", "val startedForeground = runCatching {", before)
    }

    @Test
    fun `startForeground is reached before a hung Shizuku server could be asked anything`() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val foregroundAtFirstShizukuCall = AtomicReference<Boolean?>(null)
        val serviceRef = AtomicReference<DaemonKeepAliveService?>(null)
        mockkStatic(Shizuku::class)
        every { Shizuku.pingBinder() } answers {
            foregroundAtFirstShizukuCall.compareAndSet(null, serviceRef.get()?.let { shadowOf(it).lastForegroundNotification != null } == true)
            Thread.sleep(500)
            false
        }
        val controller = Robolectric.buildService(DaemonKeepAliveService::class.java, Intent(ctx, DaemonKeepAliveService::class.java)).create()
        serviceRef.set(controller.get())
        try {
            controller.startCommand(0, 1)
            assertNotNull("startForeground was reached", shadowOf(controller.get()).lastForegroundNotification)
            foregroundAtFirstShizukuCall.get()?.let { assertTrue("a Shizuku call came before startForeground", it) }
        } finally {
            controller.destroy()
        }
    }
}
