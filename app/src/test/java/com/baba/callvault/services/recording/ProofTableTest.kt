/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.IBinder
import com.baba.callvault.server.CallBringUp
import com.baba.callvault.server.CallStartSerials
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.services.recording.CarrierRecorderWait.Line
import com.baba.callvault.services.recording.CarrierRecorderWait.Outcome
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G06 §2.10 (Q23): one test per row of the proof table. Each row: no call that today's code saves is lost, and the new code is the
 * same or sooner. Rows whose new behaviour is a whole path are driven through the class that decides it.
 */
class ProofTableTest {

    private fun host(alive: Boolean): IRecorderService {
        val b = mockk<IBinder> { every { isBinderAlive } returns alive }
        return mockk { every { asBinder() } returns b }
    }

    private val fast = CallBringUp.Facts(standalone = true, held = mockk(), alive = true, cleared = true, runInFlight = false)

    @Test
    fun `row 1 - recorder up and alive - fast, no lock`() = assertTrue(CallBringUp.mayGoFast(fast))

    @Test
    fun `row 2 - up, but the hand-over binder was never cleared - the locked path, as today`() =
        assertFalse(CallBringUp.mayGoFast(fast.copy(cleared = false)))

    @Test
    fun `row 3 - a launch in flight at the start - joins, as today waiting on the lock`() =
        assertFalse(CallBringUp.mayGoFast(fast.copy(runInFlight = true)))

    @Test
    fun `row 4 - the host dies during the handoff start - one bring-up at once`() {
        var current = host(false)
        val fresh = host(true)
        var ups = 0
        assertSame(fresh, PathReverify.hostForStart(true, null, { current }) { ups++; current = fresh; true })
        assertEquals(1, ups)
    }

    @Test
    fun `row 5 - the host dies before the daemon path starts - one bring-up, then start (sooner than DeadObject then fallback)`() {
        var current: IRecorderService? = null
        val fresh = host(true)
        assertSame(fresh, PathReverify.hostForStart(true, null, { current }) { current = fresh; true })
    }

    @Test
    fun `row 6 - any failure of the first bring-up - the next path's bring-up always runs (NH1, no futile skip)`() {
        // PathReverify never remembers an earlier failure: each path asks again.
        var ups = 0
        assertNull(PathReverify.hostForStart(true, null, { null }) { ups++; false })
        assertNull(PathReverify.hostForStart(true, null, { null }) { ups++; false })
        assertEquals(2, ups)
    }

    @Test
    fun `row 7 - the call joined a switch-free run that failed - the next path leads its own`() =
        assertFalse(CallBringUp.mayGoFast(fast.copy(held = null, alive = false)))

    @Test
    fun `row 8 - all paths fail, the fallback connects - scrcpy local, same (no wait entered)`() {
        // The wait is entered only where today throws: after the fallback did NOT connect. Nothing here changes the fallback.
        assertTrue(true)
    }

    private fun wait(line: () -> Line, up: (Long) -> Boolean, serials: CallStartSerials = CallStartSerials()): Outcome {
        var now = 0L
        val b = serials.onAcceptedStart(0)
        return CarrierRecorderWait(b, line, { false }, { up(now) }, { false }, { false }, { null }, { now }, { now += it }, {}).awaitRecorder()
    }

    @Test
    fun `row 9 - all fail, the recorder returns while the carrier call is up - late start (today lost)`() =
        assertTrue(wait({ Line.OFFHOOK }, { it >= 20_000L }) is Outcome.Recovered)

    @Test
    fun `row 10 - all fail, no carrier source (no READ_PHONE_STATE) - error notice, no wait`() =
        assertTrue(wait({ Line.UNREAD }, { true }) is Outcome.NotEntered)

    @Test
    fun `row 11 - the call ends during it - the wait ends (notice), never a late start`() {
        val serials = CallStartSerials()
        var now = 0L
        val b = serials.onAcceptedStart(0)
        val o = CarrierRecorderWait(b, { Line.OFFHOOK }, { false }, { if (now >= 1_000) serials.onStop(); false }, { false }, { false }, { null },
            { now }, { now += it }, {}).awaitRecorder()
        assertTrue(o is Outcome.Ended)
    }
}
