/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #519 item 3 (OP9, 2026-12-04): Home read SHIZUKU_KILLED ("this phone keeps stopping the recorder") with Shizuku fine. The
 * notice is by design two quick recorder deaths after a bind. One thing in that count was wrong: when CallVault itself retired its
 * own stale host (an install over, `retireShizukuService`), the host's death was counted as the phone stopping it. With one real kill
 * after an update that made two, and the notice said the phone keeps killing the recorder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnRetireIsNotAKillTest {

    private val binder = mockk<IBinder>(relaxed = true) { every { isBinderAlive } returns true }
    private val host = mockk<IRecorderService>(relaxed = true) { every { asBinder() } returns binder }

    @Before
    fun setUp() {
        ShizukuRecorderHealth.reset()
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.stop(any()) } answers { RecorderConnection.onBinderDied() }
        RecorderConnection.forceClear(TestDropReason.R)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        ShizukuRecorderHealth.reset()
        unmockkAll()
    }

    private fun deaths() = ShizukuRecorderHealth.counts().deathsAfterBind

    @Test
    fun theDeathOfAHostWeRetiredOurselvesIsNotCounted() {
        ShizukuRecorderHealth.onConnected(1_000L)
        RecorderConnection.onBinderReceived(host)

        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0)
        ShizukuRecorderHealth.onRecorderDied(2_000L) // the death of the host we just destroyed

        assertEquals(0, deaths())
    }

    @Test
    fun aRealKillAfterTheRetireStillCountsOnceTheFreshHostIsBound() {
        ShizukuRecorderHealth.onConnected(1_000L)
        RecorderConnection.onBinderReceived(host)
        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0)
        ShizukuRecorderHealth.onRecorderDied(2_000L)

        ShizukuRecorderHealth.onConnected(3_000L) // the fresh host
        ShizukuRecorderHealth.onRecorderDied(4_000L) // the phone kills it

        assertEquals(1, deaths())
    }

    @Test
    fun aHostLeftAloneBecauseItIsRecordingIsNotMarkedRetired() {
        every { host.isRecording } returns true
        ShizukuRecorderHealth.onConnected(1_000L)
        RecorderConnection.onBinderReceived(host)

        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0)
        ShizukuRecorderHealth.onRecorderDied(2_000L) // it died for another reason: a real death

        assertEquals(1, deaths())
    }
}
