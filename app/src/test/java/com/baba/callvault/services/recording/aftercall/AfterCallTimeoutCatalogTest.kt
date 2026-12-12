/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.services.recording.aftercall.AfterCallTimeoutDrive.KeepReason
import com.baba.callvault.services.recording.aftercall.AfterCallTimeoutDrive.Listed
import com.baba.callvault.services.recording.aftercall.AfterCallTimeoutDrive.Verdict
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * S9 through the REAL catalog lookup (round 2, H1). "This phone wrote it" is a catalog row with a proven origin, never the own-publish
 * ledger and never a fake that always answers yes: this phone's next call, uploaded while the first still waits, must not keep the
 * first call's Drive copy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallTimeoutCatalogTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val nameA = "20261206_101500_in_0501234567.ogg"
    private val nameB = "20261206_113000.123+0200_out_voip-whatsapp.ogg"
    private val foreign = "20261206_120000.123+0200_in_voip-whatsapp.ogg"
    private val asked = 1_700_000_000_000L - 60_000L
    private val audioId = AfterCallDecisions.UploadId("content://drive/doc/a1", 5_000, 1_700_000_000_000)
    private val audioA = Listed(nameA, audioId.uri, audioId.size, audioId.mtime)
    private val realLister = AfterCallTimeoutDrive.lister
    private var listing: List<Listed>? = null

    private fun held() = AfterCallDecisions.Held(
        displayName = nameA, uri = "content://phone/doc/$nameA".toUri(), mimeType = "audio/ogg", askedAt = asked, isVoip = false, uploadedAudio = audioId,
    )

    @Before
    fun setUp() = runBlocking {
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        AppPreferences(context).setDriveFolderUri("content://drive/tree/folder".toUri())
        AfterCallTimeoutDrive.lister = { _, _ -> listing }
    }

    @After
    fun tearDown() {
        AfterCallTimeoutDrive.lister = realLister
    }

    private suspend fun catalog(name: String, origin: RecordingOrigin) =
        RecordingCatalog.recordLocal(context, name, "content://phone/doc/$name".toUri(), 1_000L, 1L, origin)

    @Test
    fun `this phone's own next call, in the catalog, does not keep the first call's Drive copy`() = runBlocking {
        catalog(nameA, RecordingOrigin.RECORDED)
        catalog(nameB, RecordingOrigin.RECORDED)
        listing = listOf(audioA, Listed(nameB, "content://drive/doc/b1", 4_000, asked + 3_600_000))

        val v = AfterCallTimeoutDrive.verdict(context, held())

        assertTrue("the second call is ours: $v", v is Verdict.Delete)
    }

    @Test
    fun `a CallVault-named call that is not in this phone's catalog keeps the Drive copy`() = runBlocking {
        catalog(nameA, RecordingOrigin.RECORDED)
        listing = listOf(audioA, Listed(foreign, "content://drive/doc/f1", 4_000, asked + 3_600_000))

        assertEquals(KeepReason.OTHER_PHONE, (AfterCallTimeoutDrive.verdict(context, held()) as Verdict.Keep).reason)
    }

    @Test
    fun `a catalog row that only saw the file in Drive is no proof, and an unknown modified time fails closed`() = runBlocking {
        catalog(nameA, RecordingOrigin.RECORDED)
        catalog(foreign, RecordingOrigin.DRIVE_SEEN)
        listing = listOf(audioA, Listed(foreign, "content://drive/doc/f1", 4_000, asked + 1))
        assertEquals("DRIVE_SEEN is not an own writer", KeepReason.OTHER_PHONE, (AfterCallTimeoutDrive.verdict(context, held()) as Verdict.Keep).reason)

        catalog(nameB, RecordingOrigin.RECORDED)
        listing = listOf(audioA, Listed(foreign, "content://drive/doc/f2", 4_000, -1L))
        assertEquals("a missing modified time keeps the copy", KeepReason.OTHER_PHONE, (AfterCallTimeoutDrive.verdict(context, held()) as Verdict.Keep).reason)
    }
}
