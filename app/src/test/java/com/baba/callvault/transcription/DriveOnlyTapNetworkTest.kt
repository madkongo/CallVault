/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.cloud.TranscriptionService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §7.5 "Tap" / §11 (G10-F2, #216): the request of a tap on a Drive-only call follows the Drive setting: UNMETERED when
 * "Back up to Drive only on unmetered Wi-Fi" is on (G16-C `driveWifiOnly`, read, never changed), else CONNECTED. A call on the
 * phone, an unknown catalog and an after-call run keep today's constraints. The mark survives a kick's rebuild.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveOnlyTapNetworkTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp(): Unit = runBlocking {
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        AppPreferences(context).setTranscriptionService(TranscriptionService.ON_DEVICE)
        AppPreferences(context).setTranscriptionCloudMobileData(false)
        workManagerRule.start(
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build(),
        )
    }

    private fun tapNetwork(name: String = NAME): NetworkType =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(TranscriptionControl.TAP_WORK_PREFIX + name).get()
            .last().constraints.requiredNetworkType

    private suspend fun driveOnly() =
        RecordingCatalog.markDrive(context, NAME, "content://drive/$NAME".toUri(), 10L, deleteLocalAfter = false, origin = RecordingOrigin.DRIVE_SEEN)

    @Test
    fun `a tap on a Drive-only call needs a connection`() = runBlocking {
        driveOnly()
        AppPreferences(context).setDriveWifiOnly(false)

        TranscriptionScheduler.requestNow(context, NAME, userRequested = true)

        assertEquals(NetworkType.CONNECTED, tapNetwork())
    }

    @Test
    fun `with Drive on Wi-Fi only the tap waits for an unmetered network`() = runBlocking {
        driveOnly()
        AppPreferences(context).setDriveWifiOnly(true)

        TranscriptionScheduler.requestNow(context, NAME, userRequested = true)

        assertEquals(NetworkType.UNMETERED, tapNetwork())
        assertTrue("the Drive setting itself is only read", AppPreferences(context).isDriveWifiOnly())
    }

    @Test
    fun `a call on the phone keeps the no-network rule`() = runBlocking {
        RecordingCatalog.recordLocal(context, NAME, "content://device/$NAME".toUri(), 10L, 5L, RecordingOrigin.RECORDED)
        AppPreferences(context).setDriveWifiOnly(true)

        TranscriptionScheduler.requestNow(context, NAME, userRequested = true)

        assertEquals(NetworkType.NOT_REQUIRED, tapNetwork())
    }

    @Test
    fun `a name not in the catalog keeps the no-network rule`() = runBlocking {
        TranscriptionScheduler.requestNow(context, NAME, userRequested = true)

        assertEquals(NetworkType.NOT_REQUIRED, tapNetwork())
    }

    @Test
    fun `the stricter of the cloud rule and the Drive rule wins`() {
        assertEquals(NetworkType.UNMETERED, TranscriptionRouting.constraints(true, allowMobileData = false, requiresCharging = false, driveOnly = NetworkType.CONNECTED).networkType)
        assertEquals(NetworkType.NOT_ROAMING, TranscriptionRouting.constraints(true, allowMobileData = true, requiresCharging = false, driveOnly = NetworkType.CONNECTED).networkType)
        assertEquals(NetworkType.UNMETERED, TranscriptionRouting.constraints(true, allowMobileData = true, requiresCharging = false, driveOnly = NetworkType.UNMETERED).networkType)
        assertEquals(NetworkType.CONNECTED, TranscriptionRouting.constraints(false, allowMobileData = true, requiresCharging = false, driveOnly = NetworkType.CONNECTED).networkType)
        assertEquals(NetworkType.NOT_REQUIRED, TranscriptionRouting.constraints(false, allowMobileData = true, requiresCharging = true).networkType)
    }

    @Test
    fun `the Drive-only mark is a tag a kick rebuilds from`() {
        val request = TranscriptionTags.Request(TranscriptionTags.Kind.TAP, NAME, driveOnly = true)

        val parsed = TranscriptionTags.parse(TranscriptionTags.tagsFor(request))

        assertTrue(parsed.driveOnly)
        assertFalse(TranscriptionTags.parse(TranscriptionTags.tagsFor(request.copy(driveOnly = false))).driveOnly)
    }

    @Test
    fun `a rebuilt tap keeps its Drive network rule`() = runBlocking {
        driveOnly()
        AppPreferences(context).setDriveWifiOnly(true)
        TranscriptionScheduler.requestNow(context, NAME, userRequested = true)
        val tags = TranscriptionTags.parse(QueueTestKit.infos(context, TranscriptionControl.TAP_WORK_PREFIX + NAME).last().tags)

        TranscriptionScheduler.enqueueRebuilt(context, TranscriptionControl.TAP_WORK_PREFIX + NAME, tags)

        assertEquals(NetworkType.UNMETERED, tapNetwork())
    }

    private companion object {
        const val NAME = "20261120_101500_in_drive.ogg"
    }
}
