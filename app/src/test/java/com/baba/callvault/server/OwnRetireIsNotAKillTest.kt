/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import android.os.SystemClock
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
 * BabApps #519 item 3 (OP9, 2026-12-04) and round 2: Home read SHIZUKU_KILLED ("this phone keeps stopping the recorder") with Shizuku
 * fine. The notice is by design two quick recorder deaths after a bind. When CallVault itself retires its own stale host
 * (`retireShizukuService`), that host's death is not the phone's doing. It is matched BY BINDER and within the probe's own retire
 * window, as the probe's retire is, so a late death of the old host after a rebind is not counted and a real kill of the current
 * binder still is. Driven through the keep-alive's own entry, [ShizukuHostProbe.onRecorderDeath].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnRetireIsNotAKillTest {

    private fun binder() = mockk<IBinder>(relaxed = true) { every { isBinderAlive } returns true }
    private val oldBinder = binder()
    private val oldHost = mockk<IRecorderService>(relaxed = true) { every { asBinder() } returns oldBinder }
    private val freshBinder = binder()
    private val freshHost = mockk<IRecorderService>(relaxed = true) { every { asBinder() } returns freshBinder }

    @Before
    fun setUp() {
        ShizukuRecorderHealth.reset()
        ShizukuHostProbe.shared.resetForTest()
        mockkObject(ShizukuBackend)
        every { ShizukuBackend.stop(any()) } answers { RecorderConnection.onBinderDied() }
        RecorderConnection.forceClear(TestDropReason.R)
    }

    @After
    fun tearDown() {
        RecorderConnection.forceClear(TestDropReason.R)
        ShizukuRecorderHealth.reset()
        ShizukuHostProbe.shared.resetForTest()
        unmockkAll()
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun deaths() = ShizukuRecorderHealth.counts().deathsAfterBind
    private fun died(binder: IBinder) { ShizukuHostProbe.shared.onRecorderDeath(usesAdb = false, binder = binder, nowMs = now() + 1) }

    @Test
    fun theDeathOfAHostWeRetiredOurselvesIsNotCounted() {
        ShizukuRecorderHealth.onConnected(now())
        RecorderConnection.onBinderReceived(oldHost)

        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0)
        died(oldBinder)

        assertEquals(0, deaths())
    }

    @Test
    fun aLateDeathOfTheOldHostAfterARebindIsNotCountedAndTheFreshBindKeepsCounting() {
        ShizukuRecorderHealth.onConnected(now())
        RecorderConnection.onBinderReceived(oldHost)
        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0) // awaitTeardown gives up at once: the death is still to come

        ShizukuRecorderHealth.onConnected(now() + 1) // the fresh host is bound first
        died(oldBinder) // then the old host's death arrives
        assertEquals("the old host's late death is not the phone's", 0, deaths())

        died(freshBinder) // the phone kills the fresh host
        assertEquals(1, deaths())
    }

    @Test
    fun aRealKillOfTheCurrentBinderStillCountsWhenAnOldHostWasRetiredBesideIt() {
        ShizukuRecorderHealth.onConnected(now())
        RecorderConnection.onBinderReceived(freshHost)

        // The retire names an old host that is not the held one and still lives: the held binder's window must stay.
        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0, host = oldHost)
        died(freshBinder)

        assertEquals(1, deaths())
    }

    @Test
    fun aHostLeftAloneBecauseItIsRecordingIsNotMarkedRetired() {
        every { oldHost.isRecording } returns true
        ShizukuRecorderHealth.onConnected(now())
        RecorderConnection.onBinderReceived(oldHost)

        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0)
        died(oldBinder) // it died for another reason: a real death

        assertEquals(1, deaths())
    }

    @Test
    fun aRetireWithNoHostDoesNotEraseAPendingMark() {
        ShizukuRecorderHealth.onConnected(now())
        ShizukuRecorderHealth.onRecorderRetiredByUs(oldBinder, now())
        ShizukuRecorderHealth.onRecorderRetiredByUs(null, now() + 1) // a retire that named no host
        ShizukuRecorderHealth.onConnected(now() + 2)
        died(oldBinder)
        assertEquals(0, deaths())
    }

    @Test
    fun aDeathLongAfterTheRetireWindowCountsAgain() {
        ShizukuRecorderHealth.onConnected(now())
        RecorderConnection.onBinderReceived(oldHost)
        RecorderBackend.retireShizukuService(TestDropReason.R, timeoutMs = 0)
        ShizukuRecorderHealth.onConnected(now() + 1)

        ShizukuHostProbe.shared.onRecorderDeath(false, oldBinder, now() + ShizukuHostProbe.OWN_RETIRE_WINDOW_MS + 10_000L)

        assertEquals(1, deaths())
    }
}
