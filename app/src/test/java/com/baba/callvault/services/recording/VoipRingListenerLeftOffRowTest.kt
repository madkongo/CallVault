/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * W3-G08 §5.3 (N2-076): the Settings "allow it again" row and its tap, on the real preferences and a real (shadow)
 * NotificationManager. The sync table itself is pinned in [VoipRingListenerAccessTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipRingListenerLeftOffRowTest {

    private lateinit var app: Application
    private lateinit var component: ComponentName

    private val access get() = app.getSharedPreferences("voip_ring_listener", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        component = ComponentName(app, VoipRingListenerService::class.java)
        mockkObject(VoipRingListenerAccess)
        every { VoipRingListenerAccess.requestSync(any()) } just runs
    }

    @After
    fun tearDown() {
        access.edit().clear().commit()
        unmockkAll()
    }

    private fun state(wanted: Boolean, userOff: Boolean, granted: Boolean) {
        AppPreferences(app).setVoipRecordingEnabled(wanted)
        access.edit().putBoolean("user_off", userOff).commit()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationListenerAccessGranted(component, granted)
    }

    /** A context whose access preferences refuse every commit. */
    private fun failingCommitContext(): Context {
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putBoolean(any(), any()) } returns editor
        every { editor.commit() } returns false
        val prefs = mockk<SharedPreferences>()
        every { prefs.edit() } returns editor
        every { prefs.getBoolean(any(), any()) } returns false
        return object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "voip_ring_listener") prefs else super.getSharedPreferences(name, mode)
        }
    }

    @Test
    fun `the row shows only when app calls are on, the user turned it off, and the system agrees`() {
        for (wanted in listOf(false, true)) for (userOff in listOf(false, true)) for (granted in listOf(false, true)) {
            state(wanted, userOff, granted)
            assertEquals(
                "wanted=$wanted userOff=$userOff granted=$granted",
                wanted && userOff && !granted,
                VoipRingListenerAccess.isLeftOff(app),
            )
        }
    }

    @Test
    fun `an unreadable system shows no row`() {
        state(wanted = true, userOff = true, granted = false)
        val noService = object : ContextWrapper(app) {
            override fun getSystemService(name: String): Any? = if (name == Context.NOTIFICATION_SERVICE) null else super.getSystemService(name)
        }
        assertFalse(VoipRingListenerAccess.isLeftOff(noService))
    }

    @Test
    fun `allow again clears the user's off and queues one sync`() {
        state(wanted = true, userOff = true, granted = false)
        assertTrue(VoipRingListenerAccess.allowAgain(app))
        assertFalse(access.getBoolean("user_off", true))
        verify(exactly = 1) { VoipRingListenerAccess.requestSync(any()) }
    }

    @Test
    fun `allow again that cannot be saved leaves the user's off set and queues nothing`() {
        state(wanted = true, userOff = true, granted = false)
        assertFalse(VoipRingListenerAccess.allowAgain(failingCommitContext()))
        assertTrue(access.getBoolean("user_off", false))
        verify(exactly = 0) { VoipRingListenerAccess.requestSync(any()) }
    }

    @Test
    fun `marking left off writes approved-by-us false and user off true together`() {
        access.edit().putBoolean("approved_by_us", true).putBoolean("user_off", false).commit()
        VoipRingListenerAccess.RealPort(app).markLeftOff()
        assertFalse(access.getBoolean("approved_by_us", true))
        assertTrue(access.getBoolean("user_off", false))
    }

    @Test
    fun `marking left off that cannot commit throws instead of pretending`() {
        val failed = runCatching { VoipRingListenerAccess.RealPort(failingCommitContext()).markLeftOff() }.exceptionOrNull()
        assertTrue(failed is IllegalStateException)
    }
}
