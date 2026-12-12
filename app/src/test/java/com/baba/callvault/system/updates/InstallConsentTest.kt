/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.updates.UpdateInstallConsent.Record
import com.baba.callvault.system.updates.UpdateInstallConsent.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** W3-G17 14.2 (N2): every row of the consent table, with a fake clock and boot count, and the record's life in the preferences. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstallConsentTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tap = Record(bootCount = 7, tapElapsedMs = 1_000_000L, tag = "v2.5.2")
    private val window = UpdateInstallConsent.WINDOW_MS

    @Test fun `same release, same boot, inside ten minutes installs`() {
        assertEquals(Verdict.INSTALL, UpdateInstallConsent.decide(tap, "v2.5.2", 7, tap.tapElapsedMs))
        assertEquals(Verdict.INSTALL, UpdateInstallConsent.decide(tap, "v2.5.2", 7, tap.tapElapsedMs + window))
    }

    @Test fun `a job that starts after ten minutes is download-only`() {
        assertEquals(Verdict.EXPIRED, UpdateInstallConsent.decide(tap, "v2.5.2", 7, tap.tapElapsedMs + window + 1))
    }

    @Test fun `a newer release arriving after the tap is download-only`() {
        assertEquals(Verdict.OTHER_TAG, UpdateInstallConsent.decide(tap, "v2.5.3", 7, tap.tapElapsedMs + 1))
    }

    @Test fun `a reboot, or a boot count that cannot be read, is download-only`() {
        assertEquals(Verdict.OTHER_BOOT, UpdateInstallConsent.decide(tap, "v2.5.2", 8, tap.tapElapsedMs + 1))
        assertEquals(Verdict.OTHER_BOOT, UpdateInstallConsent.decide(tap, "v2.5.2", -1, tap.tapElapsedMs + 1))
        assertEquals(Verdict.OTHER_BOOT, UpdateInstallConsent.decide(tap.copy(bootCount = -1), "v2.5.2", -1, tap.tapElapsedMs + 1))
    }

    @Test fun `no record is download-only`() {
        assertEquals(Verdict.NO_RECORD, UpdateInstallConsent.decide(null, "v2.5.2", 7, tap.tapElapsedMs))
    }

    @Test fun `an elapsed clock that went backwards is not consent`() {
        assertEquals(Verdict.EXPIRED, UpdateInstallConsent.decide(tap, "v2.5.2", 7, tap.tapElapsedMs - 1))
    }

    @Test fun `the record round-trips and anything else parses to no consent`() {
        assertEquals(tap, UpdateInstallConsent.parse(UpdateInstallConsent.encode(tap)))
        assertEquals(tap.copy(tag = "v2,5"), UpdateInstallConsent.parse(UpdateInstallConsent.encode(tap.copy(tag = "v2,5"))))
        listOf(null, "", "7", "7,1000", "x,1000,v1", "7,y,v1", "7,1000,").forEach { assertNull(it, UpdateInstallConsent.parse(it)) }
    }

    // --- the consent survives a job's own pauses (round 3) ------------------------------------------------------------------

    private val prefs get() = AppPreferences(context)

    @Before fun bootAndClean() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        prefs.setUpdateInstallConsent(null)
    }

    private fun later(d: Duration) = ShadowSystemClock.advanceBy(d)

    @Test fun `a started job keeps its consent for a day, a fresh one only for ten minutes`() {
        val kept = tap.copy(continued = true)
        assertEquals(Verdict.INSTALL, UpdateInstallConsent.decide(kept, "v2.5.2", 7, tap.tapElapsedMs + Duration.ofHours(23).toMillis()))
        assertEquals(Verdict.EXPIRED, UpdateInstallConsent.decide(kept, "v2.5.2", 7, tap.tapElapsedMs + Duration.ofHours(25).toMillis()))
        assertEquals(Verdict.EXPIRED, UpdateInstallConsent.decide(tap, "v2.5.2", 7, tap.tapElapsedMs + Duration.ofHours(1).toMillis()))
        assertEquals("the day does not help another release", Verdict.OTHER_TAG, UpdateInstallConsent.decide(kept, "v2.5.3", 7, tap.tapElapsedMs + 1))
        assertEquals("nor another boot", Verdict.OTHER_BOOT, UpdateInstallConsent.decide(kept, "v2.5.2", 8, tap.tapElapsedMs + 1))
    }

    @Test fun `a record from an older build parses as a fresh one, and a kept one round-trips`() {
        assertEquals(tap, UpdateInstallConsent.parse("7,1000000,v2.5.2"))
        val kept = tap.copy(continued = true)
        assertEquals(kept, UpdateInstallConsent.parse(UpdateInstallConsent.encode(kept)))
        assertFalse(UpdateInstallConsent.parse(UpdateInstallConsent.encode(tap))!!.continued)
    }

    @Test fun `a job that starts inside the window keeps the consent for its reruns`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        later(Duration.ofMinutes(1))

        val first = UpdateInstallConsent.begin(context)
        assertTrue(first!!.continued)
        assertNotNull("still stored after the first run starts", prefs.getUpdateInstallConsent())
        UpdateInstallConsent.settle(context, InstallOutcome.STOPPED) // the run paused itself: the job is not finished
        later(Duration.ofHours(2)) // a slow link: the rerun comes long after the ten minutes

        val rerun = UpdateInstallConsent.begin(context)

        assertEquals(Verdict.INSTALL, UpdateInstallConsent.decideNow(context, rerun, "v2.5.2"))
    }

    @Test fun `the consent is cleared when the job really finishes`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        UpdateInstallConsent.begin(context)

        UpdateInstallConsent.settle(context, InstallOutcome.COMMITTED)

        assertNull(prefs.getUpdateInstallConsent())
        assertEquals(Verdict.NO_RECORD, UpdateInstallConsent.decideNow(context, UpdateInstallConsent.begin(context), "v2.5.2"))
    }

    @Test fun `every outcome that does not ask for a rerun clears it and every one that does keeps it`() {
        InstallOutcome.entries.forEach { outcome ->
            UpdateInstallConsent.grant(context, "v2.5.2")
            UpdateInstallConsent.begin(context)

            UpdateInstallConsent.settle(context, outcome)

            assertEquals("$outcome", outcome.retriesLater, prefs.getUpdateInstallConsent() != null)
        }
    }

    @Test fun `a job that starts late is download-only and leaves nothing behind`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        later(Duration.ofMinutes(11)) // it waited for Wi-Fi: the old rule

        val record = UpdateInstallConsent.begin(context)

        assertEquals(Verdict.EXPIRED, UpdateInstallConsent.decideNow(context, record, "v2.5.2"))
        assertNull(prefs.getUpdateInstallConsent())
    }

    @Test fun `a kept consent runs out after a day`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        UpdateInstallConsent.begin(context)
        later(Duration.ofHours(25))

        assertEquals(Verdict.EXPIRED, UpdateInstallConsent.decideNow(context, UpdateInstallConsent.begin(context), "v2.5.2"))
    }

    @Test fun `a kept consent never installs another release or after a reboot`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        val kept = UpdateInstallConsent.begin(context)

        assertEquals(Verdict.OTHER_TAG, UpdateInstallConsent.decideNow(context, kept, "v2.5.3"))
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 8)
        assertEquals(Verdict.OTHER_BOOT, UpdateInstallConsent.decideNow(context, kept, "v2.5.2"))
    }

    @Test fun `with no tap there is nothing to keep and nothing installs`() {
        val none = UpdateInstallConsent.begin(context)

        assertNull(none)
        assertEquals(Verdict.NO_RECORD, UpdateInstallConsent.decideNow(context, none, "v2.5.2"))
    }

    // --- BabApps #563 round 4: a second tap must not shorten the consent of a job that already started ---------------------------

    @Test fun `a second tap on the same release while the job retries keeps the day, not ten minutes`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        UpdateInstallConsent.begin(context) // the job started in time: continued, counted from the first tap
        later(Duration.ofMinutes(30))

        val wrote = UpdateInstallConsent.grant(context, "v2.5.2") // the user taps again while the job waits for its rerun
        later(Duration.ofHours(3)) // the rerun comes long after ten minutes from the second tap

        assertFalse("nothing was written: the old record stays", wrote)
        assertEquals(Verdict.INSTALL, UpdateInstallConsent.decideNow(context, UpdateInstallConsent.begin(context), "v2.5.2"))
    }

    @Test fun `a second tap still ends the consent a day after the FIRST tap`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        UpdateInstallConsent.begin(context)
        later(Duration.ofHours(23))
        UpdateInstallConsent.grant(context, "v2.5.2")
        later(Duration.ofHours(2))

        assertEquals(Verdict.EXPIRED, UpdateInstallConsent.decideNow(context, UpdateInstallConsent.begin(context), "v2.5.2"))
    }

    @Test fun `a tap on another release, after a reboot or on a job that has not started writes a fresh record`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        assertTrue("not started yet: a fresh ten minutes", UpdateInstallConsent.grant(context, "v2.5.2"))
        UpdateInstallConsent.begin(context)

        assertTrue("another release", UpdateInstallConsent.grant(context, "v2.5.3"))
        assertEquals("v2.5.3", UpdateInstallConsent.parse(prefs.getUpdateInstallConsent())!!.tag)

        UpdateInstallConsent.begin(context)
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 9)
        assertTrue("another boot", UpdateInstallConsent.grant(context, "v2.5.3"))
        assertFalse(UpdateInstallConsent.parse(prefs.getUpdateInstallConsent())!!.continued)
    }
}
