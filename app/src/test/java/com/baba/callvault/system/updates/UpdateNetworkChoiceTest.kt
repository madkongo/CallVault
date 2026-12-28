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
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.updates.UpdateInstallConsent.Verdict
import com.baba.callvault.testing.IsolatedWorkManagerRule
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W3-G17 3.2 and 14.7 L2: what the Update tap does on each network, with the question pinned to the release. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateNetworkChoiceTest {

    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(context)
    private val big = 70_000_000L

    @Before fun setUp() {
        workManagerRule.start(Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        prefs.setAvailableUpdate("v9.9.9", big)
        prefs.setUpdateInstallConsent(null)
    }

    private fun constraint() =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(UpdateScheduler.INSTALL_WORK_NAME).get().single().constraints.requiredNetworkType

    private fun planOf(remaining: Long?, read: UpdateNetworkRead) = UpdateNetworkChoice.plan(remaining, read)

    @Test fun `the plan table`() {
        assertEquals(UpdateTapPlan.Start(UpdateDownloadNetwork.ANY), planOf(0L, UpdateNetworkRead.METERED).second)
        assertEquals(UpdateTapPlan.Start(UpdateDownloadNetwork.ANY), planOf(0L, UpdateNetworkRead.NONE).second)
        assertEquals(UpdateTapPlan.Start(UpdateDownloadNetwork.WIFI_ONLY), planOf(big, UpdateNetworkRead.UNMETERED).second)
        assertEquals(UpdateTapPlan.Start(UpdateDownloadNetwork.WIFI_ONLY), planOf(null, UpdateNetworkRead.UNMETERED).second)
        assertEquals(UpdateTapPlan.Ask, planOf(big, UpdateNetworkRead.METERED).second)
        assertEquals("an unknown size on mobile data asks too", UpdateTapPlan.Ask, planOf(null, UpdateNetworkRead.METERED).second)
        assertEquals(UpdateTapPlan.Start(UpdateDownloadNetwork.WIFI_ONLY), planOf(big, UpdateNetworkRead.NONE).second)
        assertEquals("nothing is spent on mobile data without an answer", UpdateTapKind.START_WAITING, planOf(null, UpdateNetworkRead.NONE).first)
    }

    @Test fun `bytes still to fetch`() {
        val dir = File(context.cacheDir, "g17a2").apply { mkdirs() }
        val apk = File(dir, "x.apk")
        apk.delete()
        assertEquals("nothing cached: all of it", big, UpdateManager.bytesStillToFetch(apk, big))
        apk.writeBytes(ByteArray(10))
        assertEquals(big - 10, UpdateManager.bytesStillToFetch(apk, big))
        assertEquals(0L, UpdateManager.bytesStillToFetch(apk, 10))
        assertNull("longer than the size: unknown", UpdateManager.bytesStillToFetch(apk, 5))
        assertNull("no size: unknown", UpdateManager.bytesStillToFetch(apk, 0))
        assertNull("a size an older build never wrote: unknown", UpdateManager.bytesStillToFetch(apk, -1))
        apk.delete()
    }

    @Test fun `on Wi-Fi the tap starts a Wi-Fi job and records the consent`() {
        assertEquals(UpdateTap.Outcome.Started, UpdateTap.request(context, UpdateNetworkRead.UNMETERED))
        assertEquals(NetworkType.UNMETERED, constraint())
        assertNotNull(prefs.getUpdateInstallConsent())
    }

    @Test fun `on mobile data the tap asks and enqueues nothing, records nothing`() {
        val outcome = UpdateTap.request(context, UpdateNetworkRead.METERED)
        assertTrue(outcome is UpdateTap.Outcome.NeedsAnswer)
        assertEquals(UpdateTap.Ask("v9.9.9", big), (outcome as UpdateTap.Outcome.NeedsAnswer).ask)
        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(UpdateScheduler.INSTALL_WORK_NAME).get().isEmpty())
        assertNull(prefs.getUpdateInstallConsent())
    }

    @Test fun `offline the tap waits for an unmetered network`() {
        assertEquals(UpdateTap.Outcome.Started, UpdateTap.request(context, UpdateNetworkRead.NONE))
        assertEquals(NetworkType.UNMETERED, constraint())
    }

    @Test fun `the answers`() {
        val ask = UpdateTap.Ask("v9.9.9", big)
        assertEquals(UpdateTap.AnswerResult.DISMISSED, UpdateTap.answer(context, ask, null))
        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(UpdateScheduler.INSTALL_WORK_NAME).get().isEmpty())
        assertEquals(UpdateTap.AnswerResult.STARTED, UpdateTap.answer(context, ask, UpdateDownloadNetwork.WIFI_ONLY))
        assertEquals(NetworkType.UNMETERED, constraint())
    }

    @Test fun `use mobile data answer starts a job that may not roam`() {
        UpdateTap.answer(context, UpdateTap.Ask("v9.9.9", big), UpdateDownloadNetwork.ANY)
        assertEquals(NetworkType.NOT_ROAMING, constraint())
    }

    @Test fun `an answer for a release that changed starts nothing`() {
        val ask = UpdateTap.Ask("v9.9.9", big)
        prefs.setAvailableUpdate("v10.0.0", big)
        assertEquals(UpdateTap.AnswerResult.STALE, UpdateTap.answer(context, ask, UpdateDownloadNetwork.ANY))
        assertTrue(WorkManager.getInstance(context).getWorkInfosForUniqueWork(UpdateScheduler.INSTALL_WORK_NAME).get().isEmpty())
        assertNull(prefs.getUpdateInstallConsent())
    }

    @Test fun `the tag and the size are written and cleared together`() {
        assertEquals(big, prefs.getAvailableUpdateSize())
        prefs.clearAvailableUpdate()
        assertNull(prefs.getAvailableUpdateTag())
        assertEquals(0L, prefs.getAvailableUpdateSize())
        assertEquals(UpdateTap.Outcome.NothingToInstall, UpdateTap.request(context, UpdateNetworkRead.UNMETERED))
    }

    @Test fun `a tap with a late consent is judged download-only after the bytes`() {
        // The worker's rule through the same seam: a tap eleven minutes old, a fake clock, no installer call.
        val record = UpdateInstallConsent.Record(3, 0L, "v9.9.9")
        val verdict = UpdateInstallConsent.decide(record, "v9.9.9", 3, UpdateInstallConsent.WINDOW_MS + 60_000)
        assertEquals(Verdict.EXPIRED, verdict)
    }

    // --- BabApps #563 round 5 (L2): unreadable is not offline ------------------------------------------------------------------------

    private fun caps(vararg have: Int): android.net.NetworkCapabilities = io.mockk.mockk {
        io.mockk.every { hasCapability(any()) } answers { firstArg<Int>() in have }
    }

    @Test fun `a service that cannot be asked, or a read that throws, is unknown and not none`() {
        assertEquals(UpdateNetworkRead.UNKNOWN, UpdateNetworkChoice.read(null as android.net.ConnectivityManager?))
        val throwing = io.mockk.mockk<android.net.ConnectivityManager> { io.mockk.every { activeNetwork } throws SecurityException("no permission") }
        assertEquals(UpdateNetworkRead.UNKNOWN, UpdateNetworkChoice.read(throwing))
    }

    @Test fun `no active network, or one without internet, is none`() {
        val noActive = io.mockk.mockk<android.net.ConnectivityManager> { io.mockk.every { activeNetwork } returns null }
        assertEquals(UpdateNetworkRead.NONE, UpdateNetworkChoice.read(noActive))
        assertEquals(UpdateNetworkRead.NONE, UpdateNetworkChoice.readFrom(null))
        assertEquals(UpdateNetworkRead.NONE, UpdateNetworkChoice.readFrom(caps()))
    }

    @Test fun `capabilities tell unmetered from metered`() {
        val net = android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
        val unmetered = android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED
        assertEquals(UpdateNetworkRead.UNMETERED, UpdateNetworkChoice.readFrom(caps(net, unmetered)))
        assertEquals(UpdateNetworkRead.METERED, UpdateNetworkChoice.readFrom(caps(net)))
    }

    @Test fun `an unknown reading makes a Wi-Fi tap wait, as before, and never asks`() {
        assertEquals(UpdateTapPlan.Start(UpdateDownloadNetwork.WIFI_ONLY), planOf(big, UpdateNetworkRead.UNKNOWN).second)
    }
}
