/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #496 (design E2 §1.2): the pairing clock, the hop marker and the counters survive a new instance; absent reads as absent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairingClockStoreTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun aFreshStoreIsAbsentNotZero() {
        val s = PairingClockStore(context)
        assertNull(s.lastKeyAuthWall())
        assertNull(s.source())
        assertEquals(HopMarker(HopStage.NONE, 0), s.marker())
        assertEquals(0L, s.lastTryWall())
        assertEquals(0, s.ineffectiveHops())
    }

    @Test
    fun everythingSurvivesANewInstance() {
        PairingClockStore(context).apply {
            setLastKeyAuth(1_700_000_000_000L, ClockSource.STAMPED)
            setMarker(HopMarker(HopStage.ARM_SENT, 12))
            setLastTryWall(5L)
            setIneffectiveHops(1)
        }
        val s = PairingClockStore(context)
        assertEquals(1_700_000_000_000L, s.lastKeyAuthWall())
        assertEquals(ClockSource.STAMPED, s.source())
        assertEquals(HopMarker(HopStage.ARM_SENT, 12), s.marker())
        assertEquals(5L, s.lastTryWall())
        assertEquals(1, s.ineffectiveHops())
    }

    @Test
    fun aGarbledStageReadsAsNone() {
        context.getSharedPreferences("cv_pairing_clock", android.content.Context.MODE_PRIVATE).edit().putString("stage", "???").commit()
        assertEquals(HopStage.NONE, PairingClockStore(context).marker().stage)
    }

    @Test
    fun theWakeAlarmPlanSurvivesANewInstanceAndDefaultsToNone() {
        assertEquals(0L, PairingClockStore(context).plannedAt())
        PairingClockStore(context).setPlannedAt(1_800_000_000_000L)
        assertEquals(1_800_000_000_000L, PairingClockStore(context).plannedAt())
    }
}
