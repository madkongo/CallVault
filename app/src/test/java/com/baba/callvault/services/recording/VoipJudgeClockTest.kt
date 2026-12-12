/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.os.Handler
import android.os.Looper
import com.baba.callvault.services.recording.VoipNormalModePolicy.PullReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** BabApps #579 round 2: the clock's own bookkeeping (when the posted confirm is due, which candidate it is for) and the pull hook's ownership. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeClockTest {

    private val looper = Looper.getMainLooper()
    private val handler = Handler(looper)

    @Test
    fun `a confirm that has run is no longer waiting, so a later pull posts the next one`() {
        var ran = 0
        val clock = VoipJudgeClock(handler, Runnable { ran++ })
        clock.reset()
        clock.schedule(2_000L)
        shadowOf(looper).idleFor(Duration.ofMillis(2_500))
        assertEquals(1, ran)
        assertNotNull("nothing is posted now: a host that is back is pulled in", clock.pull(PullReason.HOST_BACK, 0L))
        shadowOf(looper).idleFor(Duration.ofMillis(10))
        assertEquals(2, ran)
    }

    @Test
    fun `every new candidate is a new generation`() {
        val clock = VoipJudgeClock(handler, Runnable { })
        val first = clock.generation
        clock.reset()
        assertNotEquals(first, clock.generation)
        val second = clock.generation
        clock.reset()
        assertNotEquals(second, clock.generation)
    }

    @Test
    fun `a detector that stops does not clear the hook of the one that started after it`() {
        val old: () -> Unit = { }
        val newer: () -> Unit = { }
        VoipJudgePull.onHostConnected = old
        VoipJudgePull.onHostConnected = newer
        VoipJudgePull.clearIfMine(old)
        assertSame(newer, VoipJudgePull.onHostConnected)
        VoipJudgePull.clearIfMine(newer)
        assertNull(VoipJudgePull.onHostConnected)
    }
}
