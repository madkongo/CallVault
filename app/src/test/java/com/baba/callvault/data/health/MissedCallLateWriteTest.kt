/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #505 r3 (N3): the missed-call record is written after a read, so it can land late; a call that has recorded since must not get one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MissedCallLateWriteTest {

    private val store = SetupHealthStore(ApplicationProvider.getApplicationContext())

    @Test fun `a late missed-call record is dropped when a recording finished since the call began`() {
        store.recordRecorded(atMillis = 5_000L, unmeasurable = false)

        store.recordMissedForMissingPrerequisite(Prerequisite.SHIZUKU, atMillis = 4_000L, label = "x")

        assertEquals(0L, store.read().lastNotReadyAt)
    }

    @Test fun `a missed-call record for a call nothing recorded since is written`() {
        store.recordRecorded(atMillis = 1_000L, unmeasurable = false)

        store.recordMissedForMissingPrerequisite(Prerequisite.SHIZUKU, atMillis = 4_000L, label = "x")

        assertEquals(4_000L, store.read().lastNotReadyAt)
    }
}
