/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.Context
import android.os.DeadObjectException
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.ProbeOutcome
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.server.ShizukuHostProbe
import com.baba.callvault.server.ShizukuRecorderHealth
import com.baba.callvault.server.TestDropReason
import com.baba.callvault.server.fakeHost
import io.mockk.every
import io.mockk.mockkObject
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
import org.robolectric.annotation.Config

/**
 * The probe through its real environment (W3-G05 §14.6, wiring): a binder that pings but throws on `isRecording()`, in Shizuku mode with
 * no call up, is retired through the real retire step, the retire count is saved first, and the keep-alive's rebind is asked once.
 * A timeout, a call and a recording host change nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShizukuProbeEnvWiringTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val probe = ShizukuHostProbe()
    private var rewarms = 0
    private val host = fakeHost()

    @Before
    fun setUp() {
        BoundedCall.forgetForTest()
        AppPreferences(app).setPrivilegedMode(PrivilegedMode.SHIZUKU)
        ShizukuRecorderHealth.forgetRetiresForTest()
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.stop(any()) } returns Unit
        mockkObject(CallActivity)
        every { CallActivity.isActive(any<Context>()) } returns false
        RecorderConnection.forceClear(TestDropReason.R)
        RecorderConnection.onBinderReceived(host)
        app.getSharedPreferences("shizuku_host_probe", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        ShizukuRecorderHealth.forgetRetiresForTest()
        unmockkAll()
    }

    /** No teardown wait: Robolectric holds the clock still, so a timed wait would never end. */
    private fun env() = ShizukuProbeEnv(app, teardownMs = 0) { rewarms++ }

    @Test
    fun a_host_that_pings_but_throws_is_retired_and_the_keep_alive_rebinds_once() {
        every { host.isRecording } throws DeadObjectException()
        val env = ShizukuProbeEnvForTest(env(), boot = 41)

        assertEquals(ProbeOutcome.RETIRED, probe.probeOnce(env, host))

        verify { host.destroy() }
        verify { ShizukuBackend.stop(true) }
        assertEquals(1, rewarms)
        assertEquals(1, env.ledger().count(41))
    }

    @Test
    fun an_answering_host_is_left_alone() {
        every { host.isRecording } returns false

        assertEquals(ProbeOutcome.ANSWERED, probe.probeOnce(ShizukuProbeEnvForTest(env(), boot = 41), host))

        verify(exactly = 0) { host.destroy() }
        assertEquals(0, rewarms)
    }

    @Test
    fun a_throw_that_is_not_a_dead_binder_is_unknown() {
        every { host.isRecording } throws IllegalStateException()

        assertEquals(ProbeOutcome.UNKNOWN, probe.probeOnce(ShizukuProbeEnvForTest(env(), boot = 41), host))

        verify(exactly = 0) { host.destroy() }
    }

    @Test
    fun a_call_up_keeps_a_failing_host() {
        every { host.isRecording } throws DeadObjectException()
        every { CallActivity.isActive(any<Context>()) } returns true

        assertEquals(ProbeOutcome.DURING_CALL, probe.probeOnce(ShizukuProbeEnvForTest(env(), boot = 41), host))

        verify(exactly = 0) { host.destroy() }
        assertTrue(RecorderConnection.isConnected)
    }

    @Test
    fun the_saved_count_survives_a_new_environment_in_the_same_boot() {
        every { host.isRecording } throws DeadObjectException()
        probe.probeOnce(ShizukuProbeEnvForTest(env(), boot = 41), host)

        assertEquals(1, ShizukuProbeEnvForTest(env(), boot = 41).ledger().count(41))
        assertEquals(0, ShizukuProbeEnvForTest(env(), boot = 42).ledger().count(42))
        assertFalse(ShizukuRecorderHealth.probeStoodDown())
    }
}
