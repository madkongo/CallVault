/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.ShizukuBind
import com.baba.callvault.server.ShizukuStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** W3-G06 §5.2 (#367): the third READY bind in a row that delivered no binder within 10 s writes one line; anything else ends or ignores. */
class ShizukuNoBinderStreakTest {
    @Before fun before() = ShizukuNoBinderStreak.reset()
    @After fun after() = ShizukuNoBinderStreak.reset()

    private fun timeout(wait: Long = 10_000L) = ShizukuNoBinderStreak.onBindOutcome(ShizukuBind.BindTimedOut, wait)

    @Test
    fun `three binds in a row with no binder say one line, the fourth says nothing`() {
        assertNull(timeout())
        assertNull(timeout())
        assertNotNull(timeout())
        assertNull(timeout())
        assertTrue(ShizukuNoBinderStreak.isStreak())
        assertEquals(4, ShizukuNoBinderStreak.count())
    }

    @Test
    fun `a bind that got its binder ends the streak and the next one is told again`() {
        repeat(3) { timeout() }
        ShizukuNoBinderStreak.onBindOutcome(ShizukuBind.ReadyBound, 10_000L)
        assertFalse(ShizukuNoBinderStreak.isStreak())
        assertNull(timeout()); assertNull(timeout())
        assertNotNull(timeout())
    }

    @Test
    fun `a binder from any path ends it`() {
        repeat(2) { timeout() }
        ShizukuNoBinderStreak.onBinderArrived()
        assertEquals(0, ShizukuNoBinderStreak.count())
    }

    @Test
    fun `Shizuku not ready or a refused start ends it`() {
        repeat(2) { timeout() }
        ShizukuNoBinderStreak.onBindOutcome(ShizukuBind.NotReady(ShizukuStatus.NOT_RUNNING), 10_000L)
        assertEquals(0, ShizukuNoBinderStreak.count())
        timeout()
        ShizukuNoBinderStreak.onBindOutcome(ShizukuBind.StartFailed, 10_000L)
        assertEquals(0, ShizukuNoBinderStreak.count())
    }

    @Test
    fun `a stop by the call, a spared host, a lock timeout and a mode change are not bind failures`() {
        repeat(2) { timeout() }
        for (o in listOf(ShizukuBind.StoppedByCall, ShizukuBind.SparedRecordingHost, ShizukuBind.LockTimedOut, ShizukuBind.ModeChanged, ShizukuBind.StaleRetiredOut)) {
            assertNull(ShizukuNoBinderStreak.onBindOutcome(o, 10_000L))
        }
        assertEquals("neither counted nor ended", 2, ShizukuNoBinderStreak.count())
    }

    @Test
    fun `a wait shorter than ten seconds is not no binder within ten seconds`() {
        repeat(5) { assertNull(timeout(wait = 4_000L)) }
        assertEquals(0, ShizukuNoBinderStreak.count())
    }
}
