/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.SystemClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #533 GP-H1: the recorder's 24 h windows count time the phone spends asleep, which `System.nanoTime` does not. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IdleDeathReturnClockTest {

    private val env = object : IdleDeathReturn.LoggingEnv() {
        override fun isCurrent() = true
        override fun isRecording() = false
        override fun mainProcessRunning(): Boolean? = false
        override fun isStopped(): Boolean? = false
        override fun deliver() = true
        override fun sleep(ms: Long) = true
    }

    @Test
    fun `the production clock is the one that counts deep sleep`() {
        val elapsedBefore = SystemClock.elapsedRealtime()
        val before = env.nowMs()
        assertEquals("it reads elapsedRealtime", elapsedBefore, before)
        SystemClock.sleep(5 * 3_600_000L)
        assertTrue("five hours of the phone's time passed on it", env.nowMs() - before >= 5 * 3_600_000L)
        assertTrue("and it is the clock the app's own elapsed time uses", env.nowMs() == SystemClock.elapsedRealtime())
    }

    @Test
    fun `a day-old return ages out on that clock after a day of sleep`() {
        val base = env.nowMs()
        val stamps = listOf(base)
        SystemClock.sleep(25 * 3_600_000L)
        assertEquals(0, StoppedReturnPolicy.countInWindow(stamps, env.nowMs()))
    }
}
