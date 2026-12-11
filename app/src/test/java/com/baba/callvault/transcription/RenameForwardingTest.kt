/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import com.baba.callvault.data.recordings.DeviceFolderRescan
import com.baba.callvault.data.recordings.DeviceFolderRescan.Listed
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RenameMatcher
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.transcription.RenameForwarding.Resolved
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

/** G10 §11 Queue (B) `RenameForwardingTest`: every row of the §3.2 `resolve` table, the rescan's write, the prune and the Stop. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RenameForwardingTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val catalog = mutableMapOf<String, Boolean?>()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        RenameForwarding.catalogContains = { _, name -> if (name in catalog) catalog[name] else false }
    }

    @After
    fun tearDown() = QueueTestKit.reset(context, catalogued = listOf("old.ogg", "new.ogg"))

    private fun resolve(name: String) = runBlocking { RenameForwarding.resolve(context, name) }

    @Test
    fun `a name in the catalog is itself, even with a forwarding (a reused name is never forwarded)`() {
        catalog["a.ogg"] = true
        RenameForwarding.commit(context, "a.ogg", "b.ogg")
        assertEquals(Resolved.Name("a.ogg", 0), resolve("a.ogg"))
    }

    @Test
    fun `a chain reaching a catalog name answers that name, with a line`() {
        RenameForwarding.commit(context, "a.ogg", "b.ogg")
        RenameForwarding.commit(context, "b.ogg", "c.ogg")
        catalog["c.ogg"] = true

        assertEquals(Resolved.Name("c.ogg", 2), resolve("a.ogg"))
        assertTrue(QueueTestKit.timeline(context).contains("rename followed (hops=2)"))
    }

    @Test
    fun `a chain ending at a missing name is gone`() {
        RenameForwarding.commit(context, "a.ogg", "b.ogg")
        assertEquals(Resolved.Gone, resolve("a.ogg"))
        assertEquals(Resolved.Gone, resolve("never.ogg"))
    }

    @Test
    fun `a cycle, too many hops or a corrupt entry is unusable, with a line`() {
        // A commit never leaves a cycle (it drops the entry of the name renamed to), so only a damaged store holds one.
        RenameForwarding.commit(context, "a.ogg", "b.ogg")
        context.getSharedPreferences(RenameForwarding.FILE, Context.MODE_PRIVATE).edit().putString("b.ogg", "a.ogg|1").commit()
        assertTrue(resolve("a.ogg") is Resolved.Unusable)

        (0..RenameForwarding.MAX_HOPS).forEach { RenameForwarding.commit(context, "h$it", "h${it + 1}") }
        catalog["h${RenameForwarding.MAX_HOPS + 1}"] = true
        assertTrue(resolve("h0") is Resolved.Unusable)

        context.getSharedPreferences(RenameForwarding.FILE, Context.MODE_PRIVATE).edit().putString("c.ogg", "no-separator").commit()
        assertTrue(resolve("c.ogg") is Resolved.Unusable)
        assertTrue(QueueTestKit.timeline(context).contains("rename forwarding unusable (cycle)"))
    }

    @Test
    fun `an unreadable catalog is unread, never gone`() {
        catalog["a.ogg"] = null
        assertEquals(Resolved.Unread, resolve("a.ogg"))
        catalog.remove("a.ogg")
        RenameForwarding.commit(context, "a.ogg", "b.ogg")
        catalog["b.ogg"] = null
        assertEquals(Resolved.Unread, resolve("a.ogg"))
        assertEquals(null, runBlocking { RenameForwarding.nameForRun(context, "a.ogg") })
    }

    @Test
    fun `the rescan writes the forwarding when it re-links a rename`() = runBlocking {
        RenameForwarding.catalogContains = { c, n -> RecordingCatalog.contains(c, n) }
        RecordingCatalog.recordLocal(context, "old.ogg", android.net.Uri.parse("content://local/old.ogg"), 10L, 100L, origin = RecordingOrigin.RECORDED)
        val rename = RenameMatcher.Rename(
            RenameMatcher.Gone("old.ogg", "content://local/old.ogg", 10L, 100L, null),
            Listed("new.ogg", "content://local/new.ogg", 10L, 100L),
        )

        assertEquals(DeviceFolderRescan.RenameResult.RELINKED, DeviceFolderRescan.applyRename(context, rename))

        assertEquals(Resolved.Name("new.ogg", 1), RenameForwarding.resolve(context, "old.ogg"))
    }

    @Test
    fun `the prune drops entries older than 30 days and entries whose name is back in the catalog`() = runBlocking {
        val now = 100L * 24 * 60 * 60 * 1000
        RenameForwarding.commit(context, "stale.ogg", "x.ogg", nowMs = now - RenameForwarding.MAX_AGE_MS - 1)
        RenameForwarding.commit(context, "back.ogg", "y.ogg", nowMs = now)
        RenameForwarding.commit(context, "fresh.ogg", "z.ogg", nowMs = now)
        RenameForwarding.commit(context, "unread.ogg", "w.ogg", nowMs = now)
        catalog["back.ogg"] = true
        catalog["unread.ogg"] = null

        assertEquals(2, RenameForwarding.prune(context, nowMs = now))

        val left = context.getSharedPreferences(RenameForwarding.FILE, Context.MODE_PRIVATE).all.keys
        assertEquals(setOf("fresh.ogg", "unread.ogg"), left)
    }

    @Test
    fun `a recording's Stop reaches the tap queued under its old name`() = runBlocking {
        QueueTestKit.startWorkManager(workManagerRule)
        TranscriptionScheduler.runNow(context, "old.ogg", requiresCharging = true, userRequested = true)
        RenameForwarding.commit(context, "old.ogg", "new.ogg")
        val running = RunToken(RunKind.TAP, "new.ogg", RunEngine.CLOUD).also(EngineRuns::register)

        TranscriptionScheduler.stopNow(context, "new.ogg")

        assertEquals(WorkInfo.State.CANCELLED, QueueTestKit.tapInfos(context, "old.ogg").single().state)
        assertEquals(Interrupt.UserStop, running.interrupt)
    }

    @Test
    fun `a reused old name is no longer forwarded, so a Stop never reaches the other recording`() = runBlocking {
        QueueTestKit.startWorkManager(workManagerRule)
        RenameForwarding.commit(context, "A.ogg", "B.ogg")
        // Another file is renamed to A afterwards: A is a recording of its own again, with its own tap.
        RenameForwarding.commit(context, "X.ogg", "A.ogg")
        TranscriptionScheduler.runNow(context, "A.ogg", requiresCharging = true, userRequested = true)
        val newA = RunToken(RunKind.TAP, "A.ogg", RunEngine.CLOUD).also(EngineRuns::register)

        TranscriptionScheduler.stopNow(context, "B.ogg")

        assertEquals(null, newA.interrupt)
        assertEquals(WorkInfo.State.ENQUEUED, QueueTestKit.tapInfos(context, "A.ogg").single().state)
    }

    @Test
    fun `a tap on the new name replaces a tap still queued under the old name`() {
        QueueTestKit.startWorkManager(workManagerRule)
        TranscriptionScheduler.runNow(context, "old.ogg", requiresCharging = true, userRequested = true)
        RenameForwarding.commit(context, "old.ogg", "new.ogg")

        TranscriptionScheduler.runNow(context, "new.ogg", requiresCharging = true, userRequested = true)

        assertEquals("the recording would be transcribed twice", WorkInfo.State.CANCELLED, QueueTestKit.tapInfos(context, "old.ogg").single().state)
        assertEquals(WorkInfo.State.ENQUEUED, QueueTestKit.tapInfos(context, "new.ogg").single().state)
    }

    @Test
    fun `the debug hooks force the catalog and the work list unread`() = runBlocking {
        com.baba.callvault.server.DebugFaults.readForTest = { "tx_catalog_unread,tx_wm_unread" }
        RenameForwarding.catalogContains = RenameForwarding.defaultCatalogContains

        assertEquals(Resolved.Unread, RenameForwarding.resolve(context, "any.ogg"))
        assertEquals(null, TranscriptionWorkList.byTag(context, TranscriptionScheduler.TAG_RUN))
    }

    @Test
    fun `a delete reaches the work queued under the old name`() {
        val cancelled = mutableListOf<String>()
        val original = TranscriptionControl.cancelUniqueWork
        TranscriptionControl.cancelUniqueWork = { _, name -> cancelled += name }
        try {
            RenameForwarding.commit(context, "old.ogg", "new.ogg")
            TranscriptionControl.cancelFor(context, listOf("new.ogg"), TranscriptionControl.Scope.RECORDING)
            assertTrue(TranscriptionControl.TAP_WORK_PREFIX + "old.ogg" in cancelled)
            assertTrue(TranscriptionScheduler.AFTER_CALL_WORK_PREFIX + "old.ogg" in cancelled)
        } finally {
            TranscriptionControl.cancelUniqueWork = original
        }
    }
}
