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
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

    @Test fun `take reads the grant and clears it, so a re-run of the job finds none`() {
        UpdateInstallConsent.grant(context, "v2.5.2")
        val first = UpdateInstallConsent.take(context)
        assertNotNull(first)
        assertEquals("v2.5.2", first!!.tag)
        assertNull("a second start finds nothing", UpdateInstallConsent.take(context))
        assertNull(AppPreferences(context).getUpdateInstallConsent())
    }
}
