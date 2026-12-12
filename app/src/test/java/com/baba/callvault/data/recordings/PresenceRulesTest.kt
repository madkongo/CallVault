/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.DrivePresencePass.Network
import com.baba.callvault.data.recordings.DrivePresencePass.Stop
import com.baba.callvault.data.recordings.FakePresenceCopier.Answer
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.DriveCopyProtocol
import com.baba.callvault.system.storage.DriveCopyProtocol.Presence
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §3.1 (N2-127, #373, BabApps #446), `PresenceRulesTest`: table T3 (which rows are opened), one MSG_PRESENCE per URI with its own
 * timeout and a copier restart, two TIMEOUTs in a row end the pass, PRESENT stops it, back-off after 3 UNKNOWNs cleared by a definite
 * answer, the `attempted_at` floor of 1 h on a metered or throwing pass, no copier start without same-tree rows, and the listing
 * through MSG_LIST. Through the real pass over the real catalog; only the copier and the network are fakes.
 *
 * | Listing | Row | Network | Rule |
 * |---|---|---|---|
 * | Loading | any | any | nothing judged |
 * | any | another tree | any | never opened; counted |
 * | Names, non-empty | same tree, listed | any | present by listing |
 * | Names, non-empty | same tree or no tree segment, not listed | unmetered + validated | candidate, up to the cap |
 * | Names, non-empty | as above | otherwise | not opened; `postponed=metered` |
 * | Empty or no answer | same tree or no tree segment | unmetered + validated | blind candidate, up to the cap |
 * | Empty or no answer | as above | otherwise | nothing opened |
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PresenceRulesTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db get() = RecordingDatabase.get(context)
    private val dao get() = db.recordingDao()
    private val copier = FakePresenceCopier()
    private var clock = 1_000_000_000_000L
    private val wifi = Network(validated = true, unmetered = true)
    private val mobile = Network(validated = true, unmetered = false)

    private fun same(name: String) = "content://drive.test/tree/root/document/$name"
    private fun other(name: String) = "content://drive.test/tree/elsewhere/document/$name"
    private fun noTree(name: String) = "content://drive.test/document/$name"
    private fun name(i: Int) = "20260101_10%04d.000+0200_in_0501111111.ogg".format(i)

    private suspend fun driveOnly(name: String, uri: String = same(name)) =
        dao.upsert(RecordingEntry(name, driveUri = uri, driveSizeBytes = 10L, lastModified = 5L, origin = RecordingOrigin.RECORDED))

    private fun pass(net: Network = wifi, inCall: Boolean = false) =
        DrivePresencePass(context, copier.factory(), network = { net }, inCall = { inCall }, now = { clock })

    @Before
    fun setUp(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        db.driveCheckBackoffDao().pruneUncatalogued(DrivePresencePass.KIND)
        DrivePresenceStamps.clearForTest(context)
        AppPreferences(context).setDriveFolderUri("content://drive.test/tree/root".toUri())
    }

    @After
    fun tearDown(): Unit = runBlocking {
        dao.getAll().forEach { dao.deleteByName(it.displayName) }
        db.driveCheckBackoffDao().pruneUncatalogued(DrivePresencePass.KIND)
        AppPreferences(context).setDriveFolderUri(null)
    }

    @Test
    fun `a loading listing judges nothing and opens nothing`() = runBlocking {
        driveOnly(name(1))
        copier.loading = true

        val r = pass().run()

        assertEquals(Stop.LOADING, r.stop)
        assertTrue(copier.presenceCalls().isEmpty())
        assertNotNull(dao.findByName(name(1)))
    }

    @Test
    fun `a row under another tree is never opened, only counted, and with no same-tree row no copier starts`() = runBlocking {
        driveOnly(name(1), other(name(1)))
        driveOnly(name(2), other(name(2)))

        val r = pass().run()

        assertEquals(2, r.otherTree)
        assertEquals("no listing and no copier start", 0, copier.opened)
        assertTrue(copier.calls.isEmpty())
        assertNotNull(dao.findByName(name(1)))
    }

    @Test
    fun `the listing goes through MSG_LIST, a listed row is present by listing and a missing one is opened`() = runBlocking {
        driveOnly(name(1))
        driveOnly(name(2))
        driveOnly(name(3), noTree(name(3)))
        driveOnly(name(4), other(name(4)))
        copier.listing = listOf(name(1))
        copier.defaultAnswer = Answer.Of(Presence.UNKNOWN)

        val r = pass().run()

        assertEquals(DriveCopyProtocol.MSG_LIST, copier.calls.first().first)
        assertEquals("content://drive.test/tree/root", copier.calls.first().second)
        assertEquals("the unlisted same-tree row and the no-tree row are opened, nothing else", setOf(same(name(2)), noTree(name(3))), copier.presenceCalls().toSet())
        assertEquals(1, r.otherTree)
        assertEquals(Stop.DONE, r.stop)
    }

    @Test
    fun `on a metered network a listed pass opens nothing and says postponed, and the 1 h floor holds`() = runBlocking {
        driveOnly(name(1))
        driveOnly(name(2))
        copier.listing = listOf(name(1))

        val r = pass(mobile).run()

        assertTrue(copier.presenceCalls().isEmpty())
        assertTrue(r.postponedMetered)
        assertEquals(clock, DrivePresenceStamps.attemptedAt(context))
        assertEquals("a postponed pass is not a completed one", 0L, DrivePresenceStamps.checkedAt(context))
        assertFalse("a list load within the hour does not enqueue again", DrivePresenceStamps.isDue(context, clock + 59 * 60_000L))
        assertTrue(DrivePresenceStamps.isDue(context, clock + 61 * 60_000L))
    }

    @Test
    fun `a pass that throws still writes attempted_at, so it costs at most one listing an hour`() = runBlocking {
        driveOnly(name(1))
        val throwing = DrivePresencePass(context, { error("the copier could not be made") }, network = { wifi }, inCall = { false }, now = { clock })

        runCatching { throwing.run() }

        assertEquals(clock, DrivePresenceStamps.attemptedAt(context))
        assertFalse(DrivePresenceStamps.isDue(context, clock + 30 * 60_000L))
    }

    @Test
    fun `an empty listing on Wi-Fi opens blind candidates up to the cap, and the cursor rotates`() = runBlocking {
        repeat(30) { driveOnly(name(it)) }
        copier.listing = emptyList()

        val first = pass().run()

        assertEquals(Stop.CAP, first.stop)
        assertEquals(DrivePresencePass.MAX_PRESENCE_OPENS, copier.presenceCalls().size)
        assertEquals((0 until 25).map { same(name(it)) }, copier.presenceCalls())
        copier.calls.clear()
        clock += 7 * 3_600_000L

        pass().run()

        assertEquals("the next pass starts after the last name opened, and wraps", same(name(25)), copier.presenceCalls().first())
        assertTrue(copier.presenceCalls().contains(same(name(0))))
    }

    @Test
    fun `no listing on mobile data opens nothing`() = runBlocking {
        driveOnly(name(1))
        copier.listing = null

        pass(mobile).run()

        assertTrue(copier.presenceCalls().isEmpty())
        assertNotNull(dao.findByName(name(1)))
    }

    @Test
    fun `a timeout is UNKNOWN for that URI only, and the copier is restarted for the next`() = runBlocking {
        driveOnly(name(1))
        driveOnly(name(2))
        copier.listing = emptyList()
        copier.answers[same(name(1))] = Answer.TimedOut
        copier.answers[same(name(2))] = Answer.Of(Presence.GONE)

        val r = pass().run()

        assertEquals(listOf(same(name(1)), same(name(2))), copier.presenceCalls())
        assertEquals("a new copier for the URI after the timeout", 2, copier.opened)
        assertNotNull("the timed-out row is kept", dao.findByName(name(1)))
        assertNull("the next answer still counts", dao.findByName(name(2)))
        assertEquals(1, db.driveCheckBackoffDao().find(name(1), DrivePresencePass.KIND)!!.unknownCount)
        assertEquals(1, r.unknown)
    }

    @Test
    fun `two timeouts in a row end the pass, and the rest are not counted`() = runBlocking {
        (1..4).forEach { driveOnly(name(it)) }
        copier.listing = emptyList()
        copier.defaultAnswer = Answer.TimedOut

        val r = pass().run()

        assertEquals(Stop.TIMEOUTS, r.stop)
        assertEquals(2, copier.presenceCalls().size)
        assertNull("not opened, not counted", db.driveCheckBackoffDao().find(name(3), DrivePresencePass.KIND))
        assertEquals("not a completed pass", 0L, DrivePresenceStamps.checkedAt(context))
    }

    @Test
    fun `no copier restart during a call - the pass ends instead`() = runBlocking {
        (1..3).forEach { driveOnly(name(it)) }
        copier.listing = emptyList()
        copier.answers[same(name(1))] = Answer.TimedOut

        val r = pass(inCall = true).run()

        assertEquals(Stop.CALL, r.stop)
        assertEquals(1, copier.opened)
        assertEquals(1, copier.presenceCalls().size)
    }

    @Test
    fun `PRESENT proves the listing incomplete and stops the pass`() = runBlocking {
        (1..3).forEach { driveOnly(name(it)) }
        copier.listing = emptyList()
        copier.answers[same(name(1))] = Answer.Of(Presence.PRESENT)

        val r = pass().run()

        assertEquals(Stop.PRESENT, r.stop)
        assertEquals(1, copier.presenceCalls().size)
        assertEquals("a pass stopped on PRESENT is complete", clock, DrivePresenceStamps.checkedAt(context))
    }

    @Test
    fun `a copier that dies leaves the rest unknown and uncounted`() = runBlocking {
        (1..3).forEach { driveOnly(name(it)) }
        copier.listing = emptyList()
        copier.answers[same(name(1))] = Answer.Died

        val r = pass().run()

        assertEquals(Stop.COPIER_FAILED, r.stop)
        assertEquals(1, copier.presenceCalls().size)
        assertNull(db.driveCheckBackoffDao().find(name(2), DrivePresencePass.KIND))
        (1..3).forEach { assertNotNull(dao.findByName(name(it))) }
    }

    @Test
    fun `three UNKNOWNs back a row off for 7 days, doubling to 30, and a definite answer clears it`() = runBlocking {
        driveOnly(name(1))
        copier.listing = emptyList()
        val day = 86_400_000L
        val b = db.driveCheckBackoffDao()

        repeat(3) { pass().run(); clock += 7 * 3_600_000L }
        val third = b.find(name(1), DrivePresencePass.KIND)!!
        assertEquals(3, third.unknownCount)
        assertEquals(clock - 7 * 3_600_000L + 7 * day, third.nextAt)

        copier.calls.clear()
        val skipped = pass().run()
        assertTrue("in back-off: not opened", copier.presenceCalls().isEmpty())
        assertEquals(1, skipped.backoff)

        assertEquals(7 * day, DrivePresencePass.backoffNextAt(3, 0L))
        assertEquals(14 * day, DrivePresencePass.backoffNextAt(4, 0L))
        assertEquals(28 * day, DrivePresencePass.backoffNextAt(5, 0L))
        assertEquals(30 * day, DrivePresencePass.backoffNextAt(6, 0L))
        assertEquals(30 * day, DrivePresencePass.backoffNextAt(40, 0L))
        assertEquals(0L, DrivePresencePass.backoffNextAt(2, 0L))

        clock += 8 * day
        copier.answers[same(name(1))] = Answer.Of(Presence.PRESENT)
        pass().run()
        assertNull("PRESENT deletes the back-off row", b.find(name(1), DrivePresencePass.KIND))
    }

    @Test
    fun `a back-off row for a name no longer catalogued is pruned by the pass`() = runBlocking {
        driveOnly(name(1))
        db.driveCheckBackoffDao().upsert(com.baba.callvault.data.recordings.db.DriveCheckBackoffEntry("gone-from-catalog.ogg", DrivePresencePass.KIND, 2, 0L))
        copier.listing = listOf(name(1))

        pass().run()

        assertNull(db.driveCheckBackoffDao().find("gone-from-catalog.ogg", DrivePresencePass.KIND))
    }

    @Test
    fun `a list load enqueues at most every 6 h after a completed pass`() = runBlocking {
        driveOnly(name(1))
        copier.listing = listOf(name(1))

        pass().run()

        assertEquals(clock, DrivePresenceStamps.checkedAt(context))
        assertFalse(DrivePresenceStamps.isDue(context, clock + 5 * 3_600_000L))
        assertTrue(DrivePresenceStamps.isDue(context, clock + 6 * 3_600_000L + 1))
    }
}
