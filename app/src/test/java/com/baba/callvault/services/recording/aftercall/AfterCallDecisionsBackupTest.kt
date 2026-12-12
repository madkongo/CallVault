/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.setAfterCallBackupWhileWaiting
import com.baba.callvault.data.setAfterCallUnansweredHours
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import com.baba.callvault.data.recordings.UploadTombstones
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The held entry's new state: upload identity, the phone-copy cap, the sweeps' skip set, clock marks (BabApps #468 / #548). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallDecisionsBackupTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = AppPreferences(context)
    private val name = "20261106_101500_in_0501234567.ogg"
    private val uri = "content://test/tree/doc/$name".toUri()
    private val hour = 3_600_000L

    @Before
    fun clear() {
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        prefs.setAfterCallBackupWhileWaiting(true)
        prefs.setAfterCallUnanswered(AfterCallUnanswered.KEEP)
        prefs.setAfterCallUnansweredHours(24)
    }

    @After
    fun reset() {
        prefs.setAfterCallBackupWhileWaiting(true)
        prefs.setAfterCallUnanswered(AfterCallUnanswered.KEEP)
        prefs.setAfterCallUnansweredHours(24)
    }

    @Test
    fun `the new fields round-trip and an entry written before them still reads`() {
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false, askedAt = 1_000L)
        AfterCallDecisions.setDriveRouted(context, name, routed = true)
        assertEquals(true, AfterCallDecisions.recordUpload(context, name, "content://drive/a", 10L, 20L))
        assertEquals(true, AfterCallDecisions.recordUpload(context, "20261106_101500_in_0501234567.json", "content://drive/j", 3L, 4L))

        val held = AfterCallDecisions.peek(context, name)!!
        assertTrue(held.driveRouted)
        assertEquals(AfterCallDecisions.UploadId("content://drive/a", 10L, 20L), held.uploadedAudio)
        assertEquals(AfterCallDecisions.UploadId("content://drive/j", 3L, 4L), held.uploadedSidecar)

        // An old entry: only the 2.5.1 fields. It reads with defaults, and a timeout will keep its Drive copy (no upload identity).
        context.getSharedPreferences("cv_after_call_decisions", Context.MODE_PRIVATE).edit()
            .putString("old.ogg", """{"uri":"content://x/y","mime":"audio/ogg","askedAt":5,"voip":false,"notificationId":6001,"shownAt":7}""").commit()
        val old = AfterCallDecisions.peek(context, "old.ogg")!!
        assertFalse(old.driveRouted)
        assertNull(old.uploadedAudio)
        assertEquals(-1, old.shownBoot)
    }

    @Test
    fun `an upload identity that is not whole is not stored, and a name nobody holds is nothing to do`() {
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)
        assertEquals("no mtime", false, AfterCallDecisions.recordUpload(context, name, "content://drive/a", 10L, -1L))
        assertEquals("no size", false, AfterCallDecisions.recordUpload(context, name, "content://drive/a", 0L, 5L))
        assertNull(AfterCallDecisions.peek(context, name)!!.uploadedAudio)
        assertNull("not held", AfterCallDecisions.recordUpload(context, "other.ogg", "content://drive/a", 10L, 20L))
    }

    @Test
    fun `an entry with a damaged upload identity reads as having none`() {
        context.getSharedPreferences("cv_after_call_decisions", Context.MODE_PRIVATE).edit()
            .putString("bad.ogg", """{"uri":"content://x/y","mime":"audio/ogg","askedAt":5,"uploadedAudio":{"uri":"content://d","size":0,"mtime":9}}""").commit()
        assertNull(AfterCallDecisions.peek(context, "bad.ogg")!!.uploadedAudio)
    }

    @Test
    fun `backup on skips only a call on its way out, backup off skips every held call (M1 shape)`() {
        AfterCallDecisions.hold(context, "a.ogg", uri, "audio/ogg", isVoip = false)
        AfterCallDecisions.hold(context, "b.ogg", uri, "audio/ogg", isVoip = false)
        AfterCallDecisions.setDeleteRequested(context, "b.ogg", requested = true)

        assertEquals(setOf("b.ogg"), AfterCallDecisions.noUploadNamesOrNull(context, backupOn = true))
        assertEquals(setOf("a.ogg", "b.ogg"), AfterCallDecisions.noUploadNamesOrNull(context, backupOn = false))
        assertNotNull(AfterCallDecisions.pendingNamesOrNull(context))
    }

    @Test
    fun `a live tombstone takes no upload and an expired one is pruned`() {
        val now = System.currentTimeMillis()
        UploadTombstones.write(context, "gone.ogg", UploadTombstones.Source("k", 5L), now = now)
        UploadTombstones.write(context, "old.ogg", UploadTombstones.Source("k", 5L), now = now - 25 * hour)

        assertEquals(setOf("gone.ogg"), AfterCallDecisions.noUploadNamesOrNull(context, backupOn = true))
        assertEquals(setOf("gone.ogg"), UploadTombstones.liveNamesOrNull(context, now))
    }

    @Test
    fun `a tombstone matches only the source that was deleted`() {
        val now = System.currentTimeMillis()
        UploadTombstones.write(context, "x.ogg", UploadTombstones.Source("auth|1", 500L), now = now)
        assertEquals(true, UploadTombstones.matchesOrNull(context, "x.ogg", UploadTombstones.Source("auth|1", 500L), now))
        assertEquals("a newer file of the same name", false, UploadTombstones.matchesOrNull(context, "x.ogg", UploadTombstones.Source("auth|2", 500L), now))
        assertEquals("a different size", false, UploadTombstones.matchesOrNull(context, "x.ogg", UploadTombstones.Source("auth|1", 501L), now))
        assertEquals("no tombstone", false, UploadTombstones.matchesOrNull(context, "none.ogg", UploadTombstones.Source("auth|1", 500L), now))
        UploadTombstones.write(context, "unknown.ogg", null, now = now)
        assertEquals("a tombstone with no known source matches nothing", false, UploadTombstones.matchesOrNull(context, "unknown.ogg", UploadTombstones.Source("a|1", 5L), now))
        assertEquals("after 24 hours", false, UploadTombstones.matchesOrNull(context, "x.ogg", UploadTombstones.Source("auth|1", 500L), now + 25 * hour))
    }

    @Test
    fun `a held phone copy stays for the chosen period, never more than 7 days, and an unknown name is not held`() {
        prefs.setAfterCallUnansweredHours(6)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false, askedAt = 1_000_000L)
        assertEquals(true, AfterCallDecisions.keepsDeviceCopyOrNull(context, name, now = 1_000_000L + 5 * hour))
        assertEquals(false, AfterCallDecisions.keepsDeviceCopyOrNull(context, name, now = 1_000_000L + 6 * hour))
        assertEquals(false, AfterCallDecisions.keepsDeviceCopyOrNull(context, "nobody.ogg"))
        prefs.setAfterCallUnanswered(AfterCallUnanswered.WAIT)
        assertEquals("keep asking is capped at 7 days", false, AfterCallDecisions.keepsDeviceCopyOrNull(context, name, now = 1_000_000L + 169 * hour))
        assertEquals(true, AfterCallDecisions.keepsDeviceCopyOrNull(context, name, now = 1_000_000L + 167 * hour))
    }

    @Test
    fun `a first showing stamped by a wrong clock is stamped again, a valid one is kept, and the clock mark never goes down`() {
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false, askedAt = 10_000L)
        AfterCallDecisions.markShown(context, name, now = 20_000L)
        AfterCallDecisions.markShown(context, name, now = 30_000L)
        assertEquals("only the first valid showing counts", 20_000L, AfterCallDecisions.peek(context, name)!!.shownAt)
        assertEquals(30_000L, AfterCallDecisions.lastWallSeen(context))

        AfterCallDecisions.observeWall(context, 5_000L)
        assertEquals("never lowered", 30_000L, AfterCallDecisions.lastWallSeen(context))

        // A phone that came up with a past date stamps a showing behind the mark and before the ask: invalid, so a later correct one replaces it.
        AfterCallDecisions.release(context, name)
        AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false, askedAt = 10_000L)
        AfterCallDecisions.markShown(context, name, now = 1_000L) // behind the mark (30_000): stamped, but invalid
        assertFalse(AfterCallPolicy.validShownAt(AfterCallDecisions.peek(context, name)!!.shownAt, 10_000L, AfterCallDecisions.peek(context, name)!!.shownHwm, 40_000L))
        AfterCallDecisions.markShown(context, name, now = 40_000L)
        assertEquals(40_000L, AfterCallDecisions.peek(context, name)!!.shownAt)
    }

    @Test
    fun `two waiting calls never share a question id`() {
        val ids = (1..5).map { AfterCallDecisions.hold(context, "c$it.ogg", uri, "audio/ogg", isVoip = false)!!.notificationId }
        assertEquals(ids.size, ids.toSet().size)
        context.getSharedPreferences("cv_after_call_ids", Context.MODE_PRIVATE).edit().putInt("last_notification_id", ids.first() - 1).commit()
        val again = AfterCallDecisions.hold(context, "again.ogg", uri, "audio/ogg", isVoip = false)!!.notificationId
        assertFalse("the allocator skipped an id still in use", again in ids)
    }
}
