/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.aftercall

import android.Manifest
import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.AfterCallMode
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R3-H1: a timeout delete (nobody tapped anything) must never delete by name. The phone copy goes by its own URI; a Drive document goes
 * only by the URI the identity rule proved. An explicit Delete keeps today's by-name path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AfterCallTimeoutDeleteTest {

    @get:Rule val isolatedDb = IsolatedDbRule()
    @get:Rule val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261106_101500_in_0501234567.ogg"
    private val uri = "content://test/tree/doc/document/$name".toUri()
    private val driveUri = "content://drive/doc/a1".toUri()
    private val prefs = AppPreferences(context)

    private val copyCalls = mutableListOf<Pair<List<Uri>, Boolean>>()
    private var byNameCalls = 0
    private var phoneOutcome = RecordingDeleter.DeleteOutcome(deleted = true, survivors = emptyList())
    private var realCopyDeleter = AfterCallDecision.copyDeleter
    private var realByName = AfterCallDecision.recordingDeleter
    private var realVerdict = AfterCallDecision.timeoutVerdict
    private var realExists = AfterCallDecision.fileStillExists
    private var realClock = AfterCallDecisions.clock

    @Before
    fun setUp() = runBlocking {
        // #539: these pin today's delete; the trash's own routes are AfterCallTrashTest's.
        com.baba.callvault.data.trash.TrashDeleteRouter.seams = com.baba.callvault.data.trash.TrashDeleteRouter.Seams(settings = { com.baba.callvault.data.trash.RouteFakeSettings.OFF })
        workManagerRule.start(Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build())
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        prefs.setAfterCallMode(AfterCallMode.ASK)
        AfterCallDecisions.pendingNames(context).forEach { AfterCallDecisions.release(context, it) }
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        RecordingCatalog.recordLocal(context, name, uri, 1_000L, 1L, origin = RecordingOrigin.RECORDED)
        copyCalls.clear(); byNameCalls = 0
        AfterCallDecision.copyDeleter = { _, uris, record, _ -> copyCalls += uris to record; phoneOutcome }
        AfterCallDecision.recordingDeleter = { _, _, _ -> byNameCalls++; com.baba.callvault.data.trash.TrashDeleteRouter.Explicit(true) }
        AfterCallDecision.fileStillExists = { _, _ -> false }
    }

    @After
    fun tearDown() {
        com.baba.callvault.data.trash.TrashDeleteRouter.seams = com.baba.callvault.data.trash.TrashDeleteRouter.Seams.APP
        AfterCallDecision.copyDeleter = realCopyDeleter
        AfterCallDecision.recordingDeleter = realByName
        AfterCallDecision.timeoutVerdict = realVerdict
        AfterCallDecision.fileStillExists = realExists
        AfterCallDecisions.clock = realClock
        prefs.setAfterCallMode(AfterCallMode.KEEP)
    }

    private fun hold() = AfterCallDecisions.hold(context, name, uri, "audio/ogg", isVoip = false)!!

    @Test
    fun `a timeout with a Drive copy that is not provably ours deletes only the phone copy, by its URI`() = runBlocking {
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Keep(AfterCallTimeoutDrive.KeepReason.CHANGED) }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals("the deleter seam saw the phone copy and nothing else", listOf(listOf(uri) to true), copyCalls)
        assertEquals("never by name", 0, byNameCalls)
        assertNull("the wait is over", AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `a timeout whose Drive identity cannot be read keeps the Drive copy`() = runBlocking {
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> error("provider exploded") }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(listOf(listOf(uri) to true), copyCalls)
        assertEquals(0, byNameCalls)
    }

    @Test
    fun `a timeout with a proven own upload deletes the phone copy and then exactly the proven Drive URIs, with no pending record`() = runBlocking {
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(listOf(listOf(uri) to true, listOf(driveUri) to false), copyCalls)
        assertEquals(0, byNameCalls)
    }

    @Test
    fun `a phone copy that cannot be deleted keeps the call held and touches no Drive copy`() = runBlocking {
        hold()
        phoneOutcome = RecordingDeleter.DeleteOutcome(deleted = false, survivors = listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DEVICE, uri)))
        AfterCallDecision.fileStillExists = { _, _ -> true }
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }

        val deleted = AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertFalse(deleted)
        assertEquals("only the phone attempt", listOf(listOf(uri) to true), copyCalls)
        assertTrue("still waiting", AfterCallDecisions.peek(context, name) != null)
    }

    @Test
    fun `an explicit Delete still removes every copy by name, as a library delete does`() = runBlocking {
        hold()
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = false)
        assertEquals(1, byNameCalls)
        assertTrue(copyCalls.isEmpty())
    }

    @Test
    fun `a tapped Delete that the check finds undone work for is explicit, not a timeout`() = runBlocking {
        hold()
        AfterCallDecisions.setDeleteRequested(context, name, requested = true)

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals("the user's own answer", 1, byNameCalls)
        assertTrue(copyCalls.isEmpty())
    }

    // ---- M1: the user's answer and the timeout never both win ----------------------------------------------------------

    @Test
    fun `order 1, Keep first so the Keep wins and the timeout deletes nothing`() = runBlocking {
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }

        assertEquals(AfterCallDecision.KeepResult.KEPT, AfterCallDecision.keepResult(context, name))
        val deleted = AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertFalse(deleted)
        assertTrue("nothing was deleted, phone or Drive", copyCalls.isEmpty())
        assertEquals(0, byNameCalls)
    }

    @Test
    fun `order 2, the timeout first so a Keep tapped during the Drive listing is told the call is being deleted, and the delete finishes whole`() = runBlocking {
        hold()
        var keepDuringListing: AfterCallDecision.KeepResult? = null
        AfterCallDecision.timeoutVerdict = { _, _ ->
            keepDuringListing = AfterCallDecision.keepResult(context, name) // the user taps Keep while the listing runs
            AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri))
        }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(AfterCallDecision.KeepResult.ALREADY_DELETED_BY_TIMEOUT, keepDuringListing)
        assertEquals("phone and proven Drive copy, whole", listOf(listOf(uri) to true, listOf(driveUri) to false), copyCalls)
        assertNull("the wait is over", AfterCallDecisions.peek(context, name))
        assertEquals("a Keep tapped after it finished is told too", AfterCallDecision.KeepResult.ALREADY_DELETED_BY_TIMEOUT, AfterCallDecision.keepResult(context, name))
    }

    @Test
    fun `order 2b, a Keep tapped while the phone copy is being deleted is refused and leaves no half state`() = runBlocking {
        hold()
        var keepDuringDelete: AfterCallDecision.KeepResult? = null
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }
        AfterCallDecision.copyDeleter = { _, uris, record, _ ->
            if (copyCalls.isEmpty()) keepDuringDelete = AfterCallDecision.keepResult(context, name) // stands in for a Keep waiting behind the delete lock
            copyCalls += uris to record; phoneOutcome
        }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals(AfterCallDecision.KeepResult.ALREADY_DELETED_BY_TIMEOUT, keepDuringDelete)
        assertEquals(2, copyCalls.size)
        assertNull(AfterCallDecisions.peek(context, name))
    }

    @Test
    fun `a Delete tap during a timeout delete is refused, and a stale claim blocks nothing`() = runBlocking {
        hold()
        val claimed = AfterCallDecisions.claimTimeout(context, name)!!
        assertNull("the timeout owns it", AfterCallDecisions.setDeleteRequested(context, name, requested = true))
        assertNull("a second claim", AfterCallDecisions.claimTimeout(context, name))
        assertEquals(AfterCallDecision.KeepResult.ALREADY_DELETED_BY_TIMEOUT, AfterCallDecision.keepResult(context, name))
        // the worker died: its claim is old
        AfterCallDecisions.unclaimTimeout(context, name)
        AfterCallDecisions.claimTimeout(context, name, now = claimed.timeoutClaimedAt - AfterCallDecisions.CLAIM_TTL_MS - 1)
        assertEquals("a dead worker's claim does not stop the user", AfterCallDecision.KeepResult.KEPT, AfterCallDecision.keepResult(context, name))
    }

    @Test
    fun `a timeout that could not finish gives the call back, so Keep works again`() = runBlocking {
        hold()
        phoneOutcome = RecordingDeleter.DeleteOutcome(deleted = false, survivors = listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DEVICE, uri)))
        AfterCallDecision.fileStillExists = { _, _ -> true }
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Keep(AfterCallTimeoutDrive.KeepReason.CHANGED) }

        assertFalse(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true))

        assertEquals(0L, AfterCallDecisions.peek(context, name)!!.timeoutClaimedAt)
        assertEquals(AfterCallDecision.KeepResult.KEPT, AfterCallDecision.keepResult(context, name))
    }

    // ---- Round 3, N1: the claim is re-checked inside the delete lock, before EACH delete ----------------------------------

    /** A stand-in for [RecordingDeleter.deleteCopies]: [whileWaiting] runs as if the worker waited for the lock, then the precondition. */
    private fun lockedCopyDeleter(whileWaiting: (callIndex: Int) -> Unit) {
        var calls = 0
        AfterCallDecision.copyDeleter = { _, uris, record, stillWanted ->
            whileWaiting(calls++)
            if (!stillWanted()) RecordingDeleter.DeleteOutcome(false, emptyList(), failed = true)
            else { copyCalls += uris to record; phoneOutcome }
        }
    }

    @Test
    fun `a Keep tapped after the claim ran out while the timeout waited for the delete lock wins, and nothing is deleted`() = runBlocking {
        val start = System.currentTimeMillis()
        AfterCallDecisions.clock = { start }
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }
        var keep: AfterCallDecision.KeepResult? = null
        lockedCopyDeleter { call ->
            if (call == 0) {
                AfterCallDecisions.clock = { start + AfterCallDecisions.CLAIM_TTL_MS + 60_000L } // a library delete held the lock 6 min
                keep = AfterCallDecision.keepResult(context, name)
            }
        }

        val deleted = AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals("the screen says kept", AfterCallDecision.KeepResult.KEPT, keep)
        assertFalse(deleted)
        assertTrue("the file survives: nothing deleted, phone or Drive", copyCalls.isEmpty())
        assertNull("kept: the wait is over", AfterCallDecisions.peek(context, name))
        assertFalse(AfterCallDecisions.wasDeletedByTimeout(context, name))
    }

    @Test
    fun `a claim that ran out with nobody answering deletes nothing and gives the call back`() = runBlocking {
        val start = System.currentTimeMillis()
        AfterCallDecisions.clock = { start }
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }
        lockedCopyDeleter { AfterCallDecisions.clock = { start + AfterCallDecisions.CLAIM_TTL_MS + 1 } }

        assertFalse(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true))

        assertTrue(copyCalls.isEmpty())
        assertEquals("still waiting, unclaimed", 0L, AfterCallDecisions.peek(context, name)!!.timeoutClaimedAt)
    }

    @Test
    fun `a claim taken over by a second check while the first waited deletes nothing in the first and leaves the second's claim alone`() = runBlocking {
        val start = System.currentTimeMillis()
        AfterCallDecisions.clock = { start }
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }
        var second: AfterCallDecisions.Held? = null
        lockedCopyDeleter {
            AfterCallDecisions.clock = { start + AfterCallDecisions.CLAIM_TTL_MS + 1 }
            if (second == null) second = AfterCallDecisions.claimTimeout(context, name)
        }

        assertFalse(AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true))

        assertTrue(copyCalls.isEmpty())
        assertEquals("the second check still owns it", second!!.timeoutClaimedAt, AfterCallDecisions.peek(context, name)!!.timeoutClaimedAt)
    }

    @Test
    fun `once the phone copy is being deleted a Keep is refused however long the Drive delete waits, and the delete finishes whole`() = runBlocking {
        val start = System.currentTimeMillis()
        AfterCallDecisions.clock = { start }
        hold()
        AfterCallDecision.timeoutVerdict = { _, _ -> AfterCallTimeoutDrive.Verdict.Delete(listOf(driveUri)) }
        var keep: AfterCallDecision.KeepResult? = null
        lockedCopyDeleter { call ->
            if (call == 1) { // the Drive delete waits for the lock past the claim's lifetime; the phone copy is already gone
                AfterCallDecisions.clock = { start + AfterCallDecisions.CLAIM_TTL_MS + 60_000L }
                keep = AfterCallDecision.keepResult(context, name)
            }
        }

        AfterCallDecision.deleteNow(context, name, fromUnansweredCheck = true)

        assertEquals("never 'kept' for a call whose phone copy went", AfterCallDecision.KeepResult.ALREADY_DELETED_BY_TIMEOUT, keep)
        assertEquals(listOf(listOf(uri) to true, listOf(driveUri) to false), copyCalls)
        assertNull(AfterCallDecisions.peek(context, name))
    }
}
