/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.testing.SharedStateReset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** M1 (carry): "the start key did not pass" is the EXPLICIT `cv:nosecret` marker only; a stream with no marker is a transient failure and retries the normal launch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LaunchKeyStateTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        SharedStateReset.resetAll()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 5)
    }

    @After fun tearDown() { SharedStateReset.resetAll() }

    private fun state(opened: Boolean, ended: Boolean, pid: Boolean, noSecret: Boolean) = LaunchKeyState().also {
        if (opened) it.opened()
        if (ended) it.drainEnded(sawPid = pid, sawNoSecret = noSecret)
    }

    @Test fun `the explicit nosecret marker is a key failure`() = assertTrue(state(opened = true, ended = true, pid = false, noSecret = true).keyNotPassed())

    @Test fun `a stream that ended with no marker at all (a dropped command, adbd restarting) is not a key failure`() =
        assertFalse(state(opened = true, ended = true, pid = false, noSecret = false).keyNotPassed())

    @Test fun `the pid the daemon printed is kept for the cause read`() {
        val k = LaunchKeyState().also { it.opened() }
        assertNull(k.pid())
        k.observe(sawPid = true, sawNoSecret = false, pid = LaunchMarkers.Pid(77, 5L))
        k.drainEnded(sawPid = true, sawNoSecret = false)
        assertEquals(LaunchMarkers.Pid(77, 5L), k.pid())
    }

    @Test fun `a stream with a pid line is not a key failure`() = assertFalse(state(opened = true, ended = true, pid = true, noSecret = false).keyNotPassed())

    @Test fun `a stream that never opened or is still draining says nothing about the key`() {
        assertFalse(state(opened = false, ended = false, pid = false, noSecret = false).keyNotPassed())
        assertFalse(state(opened = true, ended = false, pid = false, noSecret = false).keyNotPassed())
    }

    @Test fun `the stream filter reads the markers, drops a line holding the key and passes damaged marker lines on as plain text`() {
        val secret = "0123456789abcdef0123456789abcdef"
        val f = LaunchStreamFilter(secret)
        val text = "cv:pid:123:456\ncv:nosecret\nhello $secret\ncv:pid:12\ncv:pid:abc:1\nplain\n".toByteArray()
        val passed = String(f.feed(text, text.size))
        assertEquals(LaunchMarkers.Pid(123, 456L), f.pid)
        assertTrue(f.noSecret)
        assertEquals(1, f.dropped)
        assertFalse("the key never reaches the reader", passed.contains(secret))
        assertTrue("a damaged marker is not a pid", passed.contains("cv:pid:12") && passed.contains("cv:pid:abc:1") && passed.contains("plain"))
    }

    @Test fun `a damaged pid line alone leaves no pid`() {
        val f = LaunchStreamFilter(null)
        val text = "cv:pid:12\n".toByteArray()
        f.feed(text, text.size); f.finish()
        assertNull(f.pid)
    }

    @Test fun `the key-channel memory is per boot and app version`() {
        assertFalse(KeyChannelMemory.failedHere(app))
        KeyChannelMemory.markFailedHere(app)
        assertTrue(KeyChannelMemory.failedHere(app))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 6)
        assertFalse("a new boot retries the normal way", KeyChannelMemory.failedHere(app))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 5)
        assertTrue(KeyChannelMemory.failedHere(app))
        app.getSharedPreferences(RecorderTrustStore.PREFS, android.content.Context.MODE_PRIVATE).edit().putString("key_channel_failed_for", "1:5").commit()
        assertFalse("another app version retries the normal way", KeyChannelMemory.failedHere(app))
    }

    @Test fun `a record is saved from the pid line before the delivery window closes, and never without one`() {
        FallbackLaunchWindow.open()
        val f = LaunchStreamFilter(null)
        val waiter = java.util.concurrent.atomic.AtomicReference<ChannelFailedRecord?>()
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        val t = Thread { released.set(FallbackLaunchWindow.await(2_000)); waiter.set(RecorderTrustStore.channelFailed(app)) }
        t.start()
        assertFalse("no pid line yet: nothing is saved", FallbackRecord.save(app, f))
        assertTrue("window still open", FallbackLaunchWindow.isOpen())
        val line = "cv:pid:321:654\n".toByteArray(); f.feed(line, line.size)
        assertTrue(FallbackRecord.save(app, f))
        t.join(3_000)
        assertTrue("the window was closed by the save, not by the waiter timing out", released.get())
        val rec = waiter.get()
        assertNotNull("the record was committed BEFORE the waiting delivery was released", rec)
        assertEquals(321, rec!!.pid); assertEquals(654L, rec.startTicks); assertEquals(5, rec.bootCount)
        assertFalse(FallbackLaunchWindow.isOpen())
    }

    @Test fun `two transient failures never switch a phone to the keyless fallback, two nosecret answers do`() {
        val transient = state(opened = true, ended = true, pid = false, noSecret = false)
        val nosecret = state(opened = true, ended = true, pid = false, noSecret = true)
        val max = 3
        var failures = KeyAttempts.initial(failedHere = false, max = max)
        repeat(2) { failures = KeyAttempts.afterAttempt(failures, wasFallback = false, state = transient) }
        assertFalse("the third attempt is the normal launch again", KeyAttempts.useFallback(failures, max))
        assertFalse(KeyAttempts.remember(failures, max))
        failures = KeyAttempts.initial(failedHere = false, max = max)
        repeat(2) { failures = KeyAttempts.afterAttempt(failures, wasFallback = false, state = nosecret) }
        assertTrue("the third attempt is the fallback", KeyAttempts.useFallback(failures, max))
        assertTrue(KeyAttempts.remember(failures, max))
        assertTrue("a remembered phone goes straight to the fallback", KeyAttempts.useFallback(KeyAttempts.initial(failedHere = true, max = max), max))
        assertEquals("the fallback attempt itself counts nothing", failures, KeyAttempts.afterAttempt(failures, wasFallback = true, state = nosecret))
    }
}
