/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import com.baba.callvault.testing.IsolatedDbRule
import org.junit.Rule
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #539 part B: every whole-recording user delete routes by (dialog choice x "When I delete" x trash on/off), through the real router
 * with part A's trash and the deleter as fakes. U4, U5, U7 and U10 never come here (TrashRouteCallersGuardTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TrashDeleteRouterTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261210_101500_in_0501234567.ogg"
    private val phone = "content://test/tree/r/document/$name".toUri()
    private val drive = "content://com.google.android.apps.docs.storage/document/acc%3D1%3Bdoc%3D9".toUri()
    private val item = RecordingItem(phone, name, 100L, 1L, null, null, null, number = null)

    private val trash = RouteFakeTrash()
    private var settings: TrashSettings = RouteFakeSettings()
    private val wholeDeletes = mutableListOf<List<String>>()
    private val copyDeletes = mutableListOf<Pair<List<Uri>, Boolean>>()
    private val byNameDeletes = mutableListOf<String>()
    private val cancelled = mutableListOf<String>()
    private val withdrawn = mutableListOf<Collection<String>>()
    private var names: Map<Uri, String> = mapOf(phone to name, drive to name)
    private var phoneOutcome = RecordingDeleter.DeleteOutcome(deleted = true, survivors = emptyList())

    @Before
    fun setUp() {
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(
            settings = { settings },
            trash = { trash },
            deleteWhole = { _, items, _ -> wholeDeletes += items.map { it.displayName }; RecordingDeleter.DeleteOutcome(true, emptyList()) },
            deleteCopies = { _, uris, pending, _ ->
                copyDeletes += uris to pending
                if (uris.contains(phone)) phoneOutcome else RecordingDeleter.DeleteOutcome(true, emptyList())
            },
            deleteByName = { _, it, _ -> byNameDeletes += it.displayName; true },
            nameOfCopy = { _, uri -> names[uri] },
            isDriveCopy = { _, uri -> uri == drive },
            cancelCopy = { _, n -> cancelled += n; true },
            withdrawHeld = { _, n -> withdrawn += n; n.size },
            recordingKeys = { _, n -> trash.keysOf(n) },
        )
    }

    @After
    fun tearDown() {
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams.APP
    }

    // ---- choiceFor / mustAsk: the whole matrix

    @Test
    fun `choiceFor follows the setting, and the dialog only under Ask each time`() {
        for (dialog in listOf(DeleteChoice.TRASH, DeleteChoice.PERMANENT, null)) {
            assertEquals("trash off is permanent whatever the dialog", DeleteChoice.PERMANENT,
                TrashDeleteRouter.choiceFor(dialog, RouteFakeSettings(keep = 0, default = DeleteDefault.TRASH)))
            assertEquals(DeleteChoice.TRASH, TrashDeleteRouter.choiceFor(dialog, RouteFakeSettings(default = DeleteDefault.TRASH)))
            assertEquals(DeleteChoice.PERMANENT, TrashDeleteRouter.choiceFor(dialog, RouteFakeSettings(default = DeleteDefault.PERMANENT)))
        }
        assertEquals(DeleteChoice.TRASH, TrashDeleteRouter.choiceFor(DeleteChoice.TRASH, RouteFakeSettings()))
        assertEquals(DeleteChoice.PERMANENT, TrashDeleteRouter.choiceFor(DeleteChoice.PERMANENT, RouteFakeSettings()))
    }

    @Test
    fun `Ask each time with no dialog answer is a UI bug, never a guess`() {
        try {
            TrashDeleteRouter.choiceFor(null, RouteFakeSettings())
            fail("no answer must throw")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `the dialog asks only with the trash on and Ask each time`() {
        assertTrue(TrashDeleteRouter.mustAsk(RouteFakeSettings()))
        assertFalse(TrashDeleteRouter.mustAsk(RouteFakeSettings(default = DeleteDefault.TRASH)))
        assertFalse(TrashDeleteRouter.mustAsk(RouteFakeSettings(default = DeleteDefault.PERMANENT)))
        assertFalse(TrashDeleteRouter.mustAsk(RouteFakeSettings(keep = 0)))
    }

    // ---- U1, U2, U3

    @Test
    fun `a TRASH choice trashes by name, cancels the queued uploads and withdraws a held question`() = runBlocking {
        val routed = TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH)

        assertEquals(listOf(listOf(name)), trash.trashCalls)
        assertTrue("today's delete never runs", wholeDeletes.isEmpty())
        assertEquals(listOf(name), (routed as TrashDeleteRouter.Routed.Trashed).outcome.trashed)
        assertEquals("the audio's and the details file's queued uploads", listOf(name, name.substringBeforeLast('.') + ".json"), cancelled)
        assertEquals(listOf<Collection<String>>(listOf(name)), withdrawn)
    }

    @Test
    fun `a trash carries exactly the entries it created, so its Undo never takes an older trash of the name`() = runBlocking {
        val older = TrashKey(name, com.baba.callvault.data.transcripts.db.TrashKind.RECORDING, 5L)
        trash.keys += older

        val routed = TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH) as TrashDeleteRouter.Routed.Trashed

        assertEquals(trash.keysOf(name) - older, routed.created)
        assertEquals(1, routed.created.size)
    }

    @Test
    fun `entries that cannot be read back give no keys, so the Undo restores nothing rather than guess`() = runBlocking {
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(settings = { settings }, trash = { trash }, cancelCopy = { _, _ -> true },
            withdrawHeld = { _, n -> n.size }, recordingKeys = { _, _ -> error("database closed") })

        val routed = TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH) as TrashDeleteRouter.Routed.Trashed

        assertEquals(listOf(name), routed.outcome.trashed)
        assertTrue(routed.created.isEmpty())
    }

    @Test
    fun `a PERMANENT choice is today's delete, untouched by the trash`() = runBlocking {
        val routed = TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.PERMANENT)

        assertTrue(routed is TrashDeleteRouter.Routed.Deleted)
        assertEquals(listOf(listOf(name)), wholeDeletes)
        assertTrue(trash.trashCalls.isEmpty())
        assertTrue(cancelled.isEmpty())
    }

    @Test
    fun `a trash that throws reads as failed, and nothing is cancelled or withdrawn`() = runBlocking {
        trash.throwOnTrash = IllegalStateException("database locked")

        val routed = TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH) as TrashDeleteRouter.Routed.Trashed

        assertTrue(routed.outcome.failed)
        assertTrue(routed.outcome.trashed.isEmpty())
        assertTrue(cancelled.isEmpty())
        assertTrue(withdrawn.isEmpty())
    }

    @Test
    fun `a name with a surviving copy is not withdrawn or cancelled`() = runBlocking {
        trash.answer = { TrashOutcome(emptyList(), emptyList(), listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DRIVE, drive, unknown = true)), false) }

        TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH)

        assertTrue(cancelled.isEmpty())
        assertTrue(withdrawn.isEmpty())
    }

    // ---- U6

    @Test
    fun `a trash retry moves only the surviving copies, each under its own name`() = runBlocking {
        val routed = TrashDeleteRouter.retry(context, listOf(drive), DeleteChoice.TRASH) as TrashDeleteRouter.Routed.Trashed

        assertEquals(listOf(RouteFakeTrash.CopiesCall(name, listOf(drive), hidesName = true)), trash.copiesCalls)
        assertTrue("never by name again", trash.trashCalls.isEmpty())
        assertTrue("never deleted", copyDeletes.isEmpty())
        assertEquals(listOf(name), routed.outcome.trashed)
    }

    @Test
    fun `a trash retry of a copy whose recording cannot be found keeps it, as unknown`() = runBlocking {
        names = emptyMap()

        val routed = TrashDeleteRouter.retry(context, listOf(drive), DeleteChoice.TRASH) as TrashDeleteRouter.Routed.Trashed

        assertTrue(trash.copiesCalls.isEmpty())
        assertEquals(listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DRIVE, drive, unknown = true)), routed.outcome.survivors)
    }

    @Test
    fun `a permanent retry deletes the survivors as today`() = runBlocking {
        val routed = TrashDeleteRouter.retry(context, listOf(drive), DeleteChoice.PERMANENT)

        assertTrue(routed is TrashDeleteRouter.Routed.Deleted)
        assertEquals(listOf(listOf(drive) to true), copyDeletes)
        assertTrue(trash.copiesCalls.isEmpty())
    }

    // ---- U8

    @Test
    fun `the after-call Delete trashes under Ask and Always trash, with no second question`() = runBlocking {
        for (d in listOf(DeleteDefault.ASK, DeleteDefault.TRASH)) {
            settings = RouteFakeSettings(default = d)
            assertTrue(TrashDeleteRouter.afterCallExplicit(context, item) { true }.gone)
        }
        assertEquals(2, trash.trashCalls.size)
        assertTrue(byNameDeletes.isEmpty())
    }

    @Test
    fun `the after-call Delete is permanent under Always delete and with the trash off`() = runBlocking {
        settings = RouteFakeSettings(default = DeleteDefault.PERMANENT)
        TrashDeleteRouter.afterCallExplicit(context, item) { true }
        settings = RouteFakeSettings.OFF
        TrashDeleteRouter.afterCallExplicit(context, item) { true }

        assertEquals(listOf(name, name), byNameDeletes)
        assertTrue(trash.trashCalls.isEmpty())
    }

    @Test
    fun `unreadable settings send the after-call Delete to the trash, the side that loses nothing`() = runBlocking {
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(
            settings = { throw IllegalStateException("prefs gone") }, trash = { trash },
            deleteByName = { _, it, _ -> byNameDeletes += it.displayName; true },
            cancelCopy = { _, _ -> false }, withdrawHeld = { _, _ -> 0 },
        )

        TrashDeleteRouter.afterCallExplicit(context, item) { true }

        assertEquals(1, trash.trashCalls.size)
        assertTrue(byNameDeletes.isEmpty())
    }

    @Test
    fun `an answer that changed while the trash waited trashes nothing and reports false`() = runBlocking {
        assertFalse(TrashDeleteRouter.afterCallExplicit(context, item) { false }.gone)
        assertTrue(trash.trashCalls.isEmpty())
    }

    // ---- U9

    @Test
    fun `the timeout trashes exactly the copies it was given, whatever When I delete says`() = runBlocking {
        settings = RouteFakeSettings(default = DeleteDefault.PERMANENT)

        val routed = TrashDeleteRouter.afterCallTimeout(context, name, listOf(phone), hidesName = false) { true }

        assertTrue(routed is TrashDeleteRouter.Routed.Trashed)
        assertEquals(listOf(RouteFakeTrash.CopiesCall(name, listOf(phone), hidesName = false)), trash.copiesCalls)
        assertTrue("never by name", trash.trashCalls.isEmpty())
        assertTrue(copyDeletes.isEmpty())
    }

    @Test
    fun `with the trash off the timeout deletes the phone copy first, then the Drive copy without a pending record`() = runBlocking {
        settings = RouteFakeSettings.OFF

        TrashDeleteRouter.afterCallTimeout(context, name, listOf(phone, drive), hidesName = true) { true }

        assertEquals(listOf(listOf(phone) to true, listOf(drive) to false), copyDeletes)
        assertTrue(trash.copiesCalls.isEmpty())
    }

    @Test
    fun `with the trash off a refused phone copy leaves the Drive copy alone`() = runBlocking {
        settings = RouteFakeSettings.OFF
        phoneOutcome = RecordingDeleter.DeleteOutcome(false, listOf(RecordingDeleter.CopyPlace(RecordingDeleter.CopyKind.DEVICE, phone)))

        TrashDeleteRouter.afterCallTimeout(context, name, listOf(phone, drive), hidesName = true) { true }

        assertEquals(listOf(listOf(phone) to true), copyDeletes)
    }

    // ---- review fixes (H1, M3, M8)

    @Test
    fun `every routed act runs off the main thread and to its end even when its caller is cancelled (H1)`() = runBlocking {
        val threads = ArrayList<Boolean>()
        trash.answer = { names ->
            threads += android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
            TrashOutcome(names, emptyList(), emptyList(), failed = false)
        }
        TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH)
        TrashDeleteRouter.retry(context, listOf(phone), DeleteChoice.TRASH)
        TrashDeleteRouter.afterCallExplicit(context, item) { true }
        assertEquals("a trash ran on the main thread", listOf(false, false, false), threads)

        // A caller that goes away mid-trash (the screen closed) does not stop the steps after the trash.
        withdrawn.clear()
        val started = java.util.concurrent.CountDownLatch(1)
        trash.answer = { names -> started.countDown(); Thread.sleep(300); TrashOutcome(names, emptyList(), emptyList(), failed = false) }
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH)
        }
        started.await()
        job.cancel()
        job.join()
        Thread.sleep(500)
        assertEquals("a cancelled caller skipped the held-question withdraw", listOf<Collection<String>>(listOf(name)), withdrawn.map { it.toList() })
    }

    @Test
    fun `a surviving copy with no remembered choice goes to the trash unless the trash is off (M3)`() {
        settings = RouteFakeSettings(default = DeleteDefault.ASK)
        assertEquals(DeleteChoice.TRASH, TrashDeleteRouter.unknownRetryChoice(context))
        seamsWith { throw IllegalStateException("prefs gone") }
        assertEquals(DeleteChoice.TRASH, TrashDeleteRouter.unknownRetryChoice(context))
        seamsWith { RouteFakeSettings.OFF }
        assertEquals(DeleteChoice.PERMANENT, TrashDeleteRouter.unknownRetryChoice(context))
    }

    @Test
    fun `settings that throw an Error read as unreadable and trash, never crash (M8)`() = runBlocking {
        seamsWith { throw NotImplementedError("stub") }
        TrashDeleteRouter.afterCallExplicit(context, item) { true }
        assertEquals(1, trash.trashCalls.size)
        assertTrue(byNameDeletes.isEmpty())
    }

    private fun seamsWith(read: (Context) -> TrashSettings) {
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(
            settings = read, trash = { trash },
            deleteByName = { _, it, _ -> byNameDeletes += it.displayName; true },
            cancelCopy = { _, _ -> false }, withdrawHeld = { _, _ -> 0 }, recordingKeys = { _, n -> trash.keysOf(n) },
        )
    }

    // ---- review fixes (rv-trash-integrated-sf M4, M5)

    @Test
    fun `M4 a trash that throws after journalling the call reports it trashed, with its Undo key, and says so always-on`() = runBlocking {
        trash.journalBeforeThrow = true
        trash.throwOnTrash = IllegalStateException("database locked")

        val routed = TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH) as TrashDeleteRouter.Routed.Trashed

        assertEquals("the drain finishes it: told as trashed, never as failed", listOf(name), routed.outcome.trashed)
        assertFalse(routed.outcome.failed)
        assertEquals("its Undo restores that half-done entry", trash.keysOf(name), routed.created)
        assertTrue("its queued upload is cancelled like any trashed call", name in cancelled)
        assertTrue(com.baba.callvault.system.storage.DriveCopyJournal.readForReport(context).orEmpty().contains("were left half-done"))
    }

    @Test
    fun `M5 an upload cancel that throws is said always-on and does not stop the rest`() = runBlocking {
        TrashDeleteRouter.seams = TrashDeleteRouter.Seams(settings = { settings }, trash = { trash }, withdrawHeld = { _, n -> n.size },
            recordingKeys = { _, n -> trash.keysOf(n) }, cancelCopy = { _, _ -> error("work manager down") })

        val routed = TrashDeleteRouter.deleteWhole(context, listOf(item), DeleteChoice.TRASH) as TrashDeleteRouter.Routed.Trashed

        assertEquals(listOf(name), routed.outcome.trashed)
        assertTrue(com.baba.callvault.system.storage.DriveCopyJournal.readForReport(context).orEmpty().contains("queued upload cancel(s)"))
    }
}
