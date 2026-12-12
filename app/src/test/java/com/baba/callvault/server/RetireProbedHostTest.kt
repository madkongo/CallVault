/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import android.content.Context
import android.os.DeadObjectException
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.services.recording.CallActivity
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G05 §15.3: the probe's retire re-checks everything under the lock, and never ends a recorder that is, or may be, recording. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetireProbedHostTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val probed = fakeHost()

    @Before
    fun setUp() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.stop(any()) } returns Unit
        mockkObject(CallActivity)
        every { CallActivity.isActive(any<Context>()) } returns false
        every { probed.isRecording } throws DeadObjectException()
        RecorderConnection.forceClear(TestDropReason.R)
        RecorderConnection.onBinderReceived(probed)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        unmockkAll()
    }

    @Test
    fun a_binder_that_pings_but_throws_is_destroyed_stopped_and_cleared() {
        var saved = 0

        val result = RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { saved++; true }

        assertEquals(ProbeRetire.RETIRED, result)
        assertEquals(1, saved)
        verifyOrder {
            probed.destroy()
            ShizukuBackend.stop(true)
        }
        assertFalse("the next bind starts fresh, not 'Already bound'", RecorderConnection.isConnected)
    }

    @Test
    fun the_count_is_saved_before_the_destroy() {
        val order = mutableListOf<String>()
        every { probed.destroy() } answers { order += "destroy" }

        RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { order += "saved"; true }

        assertEquals(listOf("saved", "destroy"), order)
    }

    @Test
    fun a_host_replaced_between_the_probe_and_the_lock_is_untouched() {
        val fresh = fakeHost()
        RecorderConnection.onBinderReceived(fresh)

        val result = RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { true }

        assertEquals(ProbeRetire.REPLACED, result)
        verify(exactly = 0) { probed.destroy() }
        verify(exactly = 0) { fresh.destroy() }
        verify(exactly = 0) { ShizukuBackend.stop(any()) }
        assertTrue(RecorderConnection.isConnected)
    }

    @Test
    fun a_call_up_at_the_lock_means_no_retire_and_no_count() {
        every { CallActivity.isActive(any<Context>()) } returns true
        var saved = 0

        val result = RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { saved++; true }

        assertEquals(ProbeRetire.CALL_UP, result)
        assertEquals(0, saved)
        verify(exactly = 0) { probed.destroy() }
        assertTrue(RecorderConnection.isConnected)
    }

    @Test
    fun a_host_that_answers_that_it_is_recording_is_left_alone() {
        every { probed.isRecording } returns true

        val result = RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { true }

        assertEquals(ProbeRetire.RECORDING_AT_LOCK, result)
        verify(exactly = 0) { probed.destroy() }
    }

    @Test
    fun a_host_that_answers_again_is_not_retired() {
        every { probed.isRecording } returns false

        val result = RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { true }

        assertEquals(ProbeRetire.ANSWERED_AT_LOCK, result)
        verify(exactly = 0) { probed.destroy() }
    }

    @Test
    fun the_built_in_mode_is_left_alone() {
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.STANDALONE)

        val result = RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { true }

        assertEquals(ProbeRetire.MODE_CHANGED, result)
        verify(exactly = 0) { probed.destroy() }
    }

    @Test
    fun a_count_that_could_not_be_saved_means_no_destroy() {
        val result = RecorderBackend.retireProbedHost(app, probed, teardownMs = 0) { false }

        assertEquals(ProbeRetire.REFUSED, result)
        verify(exactly = 0) { probed.destroy() }
        verify(exactly = 0) { ShizukuBackend.stop(any()) }
    }
}
