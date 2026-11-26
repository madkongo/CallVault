/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #432, round 2: a call whose file was finished and of real size but could not be measured (the scrcpy path, an older
 * recorder) is RECORDED. It must not read as "your next call will confirm recording works" for ever, must keep the missed-call
 * warnings armed, and must clear a failure an earlier call raised.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupHealthRecordedTest {

    private lateinit var store: SetupHealthStore
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        store = SetupHealthStore(context)
    }

    private fun derive() = SetupHealthDeriver.derive(store.read(), "fp")

    @Test
    fun `a finished call that could not be measured counts as recorded and not as verified`() {
        store.record(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), 7_000L, "Dana", "fp", callAt = 6_900L)
        val facts = store.read()
        assertEquals(7_000L, facts.lastRecordedAt)
        assertEquals(0L, facts.lastVerifiedAt)
        assertTrue(facts.everRecorded)
    }

    @Test
    fun `the other unverified reasons and a call that never connected do not count as recorded`() {
        for (reason in UnverifiedReason.entries.filter { it != UnverifiedReason.NOT_MEASURED }) {
            store.record(CallOutcome.Unverified(reason), 7_000L, "Dana", "fp")
        }
        store.record(CallOutcome.NotConnected, 7_100L, "Dana", "fp")
        assertEquals(0L, store.read().lastRecordedAt)
        assertFalse(store.read().everRecorded)
    }

    @Test
    fun `a recorded call clears a failure an earlier call raised`() {
        store.record(CallOutcome.Failed(FailureReason.PART_SILENT), 5_000L, "Dana", "fp", callAt = 4_900L)
        assertTrue(derive() is SetupHealth.LastCallFailed)
        store.record(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), 8_000L, "Dana", "fp")
        assertEquals(SetupHealth.RecordedUnchecked(8_000L), derive())
    }

    @Test
    fun `a failure after the recorded call still shows`() {
        store.record(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), 5_000L, "Dana", "fp")
        store.record(CallOutcome.Failed(FailureReason.SIDE_LOST), 9_000L, "Dana", "fp", callAt = 8_900L)
        assertTrue(derive() is SetupHealth.LastCallFailed)
    }

    @Test
    fun `a fresh install with one recorded unmeasured call is no longer unverified for ever`() {
        assertEquals(SetupHealth.Unverified, derive())
        store.record(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), 5_000L, "Dana", "fp")
        assertEquals(SetupHealth.RecordedUnchecked(5_000L), derive())
    }

    @Test
    fun `a verified call after the recorded one is verified, one before it is not shown over it`() {
        store.record(CallOutcome.Verified, 3_000L, "Dana", "fp")
        store.record(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), 5_000L, "Dana", "fp")
        assertEquals(SetupHealth.RecordedUnchecked(5_000L), derive())
        store.record(CallOutcome.Verified, 6_000L, "Dana", "fp")
        assertEquals(SetupHealth.Verified(6_000L), derive())
    }

    @Test
    fun `the missed-call warnings stay armed on a phone that has only recorded unmeasured calls`() {
        store.record(CallOutcome.Unverified(UnverifiedReason.NOT_MEASURED), 5_000L, "Dana", "fp")
        store.recordMissedForMissingPrerequisite(Prerequisite.RECORDING_FOLDER, 9_000L, "Eli")
        assertTrue(store.read().lastNotReadyAt > 0L)
        assertTrue(store.read().everRecorded)
    }

    @Test
    fun `a recorded-unchecked card is not a problem`() {
        assertFalse(SetupHealth.RecordedUnchecked(1L).isProblem)
    }

    @Test
    fun `the card line is true and not the never-ending next-call promise`() {
        assertEquals(
            "Calls are being recorded. This phone's recording method can't be checked automatically yet.",
            context.getString(R.string.home_health_recorded_unchecked),
        )
    }
}
