/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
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

/** The attach offer is made on every rescan, from the catalog, not only for a file that is new in this scan. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForgottenOfferTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    private val old = "offer-old.ogg"
    private val fresh = "offer-fresh.ogg"
    private val print = FileFingerprint(900L, 5_000L, "h")

    private fun notes() = TranscriptDatabase.get(context).noteDao()

    @Before
    fun clean() = runBlocking {
        listOf(old, fresh).forEach { RecordingCatalog.removeName(context, it, CascadeReason.USER_DELETE) }
        ForgottenRecordings.all(context).forEach { ForgottenRecordings.remove(context, it.key) }
        context.getSharedPreferences("cv_forgotten_suggested", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        notes().upsertNote(RecordingNoteEntry(old, "mine", 1L))
        ForgottenRecordings.park(context, RecordingEntry(old, localUri = "content://dev/$old", localSizeBytes = 900L, lastModified = 5_000L, fingerprint = print.encode(), origin = RecordingOrigin.RECORDED))
        Unit
    }

    private fun row(name: String, fingerprint: FileFingerprint? = print, size: Long = 900L, modified: Long = 5_000L) =
        RecordingEntry(name, localUri = "content://dev/$name", localSizeBytes = size, lastModified = modified, fingerprint = fingerprint?.encode(), origin = RecordingOrigin.RECORDED)

    @Test
    fun `a catalogued file with the same fingerprint and no data of its own is offered the forgotten call`() = runBlocking {
        val matches = ForgottenRecordings.offerCandidates(context, listOf(row(fresh)))
        assertEquals(listOf(fresh), matches.map { it.to.name })
    }

    @Test
    fun `a file that already has data of its own is not offered one`() = runBlocking {
        notes().upsertNote(RecordingNoteEntry(fresh, "its own", 1L))
        assertTrue(ForgottenRecordings.offerCandidates(context, listOf(row(fresh))).isEmpty())
    }

    @Test
    fun `without a fingerprint on either side size, container and time decide`() = runBlocking {
        ForgottenRecordings.all(context).forEach { ForgottenRecordings.remove(context, it.key) }
        notes().upsertNote(RecordingNoteEntry(old, "mine", 1L))
        ForgottenRecordings.park(context, RecordingEntry(old, localUri = "content://dev/$old", localSizeBytes = 900L, lastModified = 5_000L, origin = RecordingOrigin.RECORDED))

        assertEquals(1, ForgottenRecordings.offerCandidates(context, listOf(row(fresh, fingerprint = null, modified = 6_000L))).size)
        assertTrue(ForgottenRecordings.offerCandidates(context, listOf(row(fresh, fingerprint = null, modified = 9_000L))).isEmpty())
    }

    @Test
    fun `only the first records are matched in one scan`() = runBlocking {
        assertTrue(ForgottenRecordings.offerCandidates(context, listOf(row(fresh)), limit = 0).isEmpty())
    }

    @Test
    fun `a pair is notified once`() = runBlocking {
        org.robolectric.Shadows.shadowOf(context as android.app.Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val matches = ForgottenRecordings.offerCandidates(context, listOf(row(fresh)))

        assertEquals(1, ForgottenAttachNotifier.offer(context, matches))
        assertEquals(0, ForgottenAttachNotifier.offer(context, matches))
    }

    @Test
    fun `without the notification permission nothing counts as offered, so it is offered once the permission is there`() = runBlocking {
        val app = context as android.app.Application
        org.robolectric.Shadows.shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val matches = ForgottenRecordings.offerCandidates(context, listOf(row(fresh)))
        assertEquals("not posted, so not offered", 0, ForgottenAttachNotifier.offer(context, matches))

        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)

        assertEquals(1, ForgottenAttachNotifier.offer(context, matches))
    }

    @Test
    fun `the offer is also there in the app, with no permission needed, until the user says no`() = runBlocking {
        RecordingCatalog.recordLocal(context, fresh, android.net.Uri.parse("content://dev/$fresh"), 900L, 5_000L, origin = RecordingOrigin.RECORDED)
        com.baba.callvault.data.recordings.db.RecordingDatabase.get(context).recordingDao().setFingerprint(fresh, "content://dev/$fresh", print.encode())
        assertEquals(fresh, ForgottenRecordings.pendingFor(context, fresh)?.to?.name)

        val match = ForgottenRecordings.pendingFor(context, fresh)!!
        ForgottenRecordings.decline(context, match.forgotten.key, fresh)

        assertNull("a declined pair is never shown again", ForgottenRecordings.pendingFor(context, fresh))
        assertTrue("and not offered by notification either", ForgottenAttachNotifier.offer(context, listOf(match)) == 0)
    }

    @Test
    fun `the app offer is only for the file it is about`() = runBlocking {
        assertNull(ForgottenRecordings.pendingFor(context, "somebody-else.ogg"))
    }

    @Test
    fun `the debug report says how many forgotten calls are kept, and nothing when there are none`() = runBlocking {
        assertNotNull(ForgottenRecordings.reportLine(context))
        assertTrue(ForgottenRecordings.reportLine(context)!!.contains("1"))
        ForgottenRecordings.all(context).forEach { ForgottenRecordings.remove(context, it.key) }
        assertNull(ForgottenRecordings.reportLine(context))
    }
}
