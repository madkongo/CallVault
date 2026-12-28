/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.UnstarRisk.Kind
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** #690 D20-D22: removing a tag goes through the same check as an unstar, judged once for the batch, and holds its calls until saved. */
class MarkRemovalTest {

    private val day = 24L * 60L * 60L * 1000L
    private val now = 1_754_300_000_000L
    private val template = AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE

    private fun call(n: Int) = "2026010${n}_101010.000+0200_in_050111111$n.ogg"
    private val keepsTag = call(1)
    private val starred = call(2)
    private val trashed = call(3)
    private val parked = "forgotten:" + call(4)
    private val old = call(5)
    private val recent = call(6)

    private fun rules(local: Int = 30, cap: Long = 0L) = UnstarRisk.Rules(local, 0, cap, StorageTarget.LOCAL, template, emptySet())

    private fun row(n: String, ageDays: Double, size: Long = 100L) =
        RecordingEntry(n, "content://dev/$n", null, size, null, now - (ageDays * day).toLong(), origin = RecordingOrigin.RECORDED)

    private class Env(
        var rules: UnstarRisk.Rules,
        var catalogue: List<RecordingEntry>?,
        var stars: Set<String> = emptySet(),
        var assignments: Map<String, Set<String>> = emptyMap(),
        var trashed: Set<String>? = emptySet(),
        val now: Long,
        var supersededNames: Set<String>? = emptySet(),
    ) : MarkRemoval.Env {
        val enqueued = mutableListOf<Set<String>>()
        val pendingDone = mutableListOf<() -> Unit>()
        val lines = mutableListOf<String>()
        override suspend fun rules() = rules
        override suspend fun catalogue() = catalogue
        override suspend fun superseded() = supersededNames
        override suspend fun stars() = stars
        override suspend fun assignments() = assignments
        override suspend fun trashedNames() = trashed
        override suspend fun marked() = stars + assignments.keys
        override fun now() = now
        override fun cleanupHour() = 3
        override fun cleanupMinute() = 0
        override fun enqueue(act: MarkRemoval.Act, tag: String, subjects: Set<String>, done: () -> Unit) {
            enqueued += subjects
            pendingDone += done
        }
        override fun record(line: SafeLine) { lines += line.render() }
        override fun debug(message: String) {}
    }

    private fun env(rules: UnstarRisk.Rules = rules()) = Env(
        rules = rules,
        catalogue = listOf(row(keepsTag, 90.0), row(starred, 90.0), row(trashed, 90.0), row(old, 90.0), row(recent, 1.0), row(parked, 1.0)),
        stars = setOf(starred),
        assignments = mapOf(keepsTag to setOf("Work", "Family"), starred to setOf("Work"), trashed to setOf("Work"), parked to setOf("Work"), old to setOf("Work"), recent to setOf("Work")),
        trashed = setOf(trashed),
        now = now,
    )

    @Test fun `a batch asks only for the calls that lose their last mark and could be deleted, counting a parked one as unknown`() = runBlocking {
        val e = env()
        val core = MarkRemoval.Core(e, ConcurrentHashMap.newKeySet())

        val out = core.begin(MarkRemoval.Act.REMOVE_FROM_COLLECTION, "Work", setOf(keepsTag, starred, trashed, parked, old, recent))

        val ask = (out as MarkRemoval.Outcome.Asking).ask
        // The old call (ASK) and the parked one (UNKNOWN: its tag may protect a renamed file by size). Not the one keeping another
        // tag, not the starred one, not the trashed one (the trash's to empty), not the recent one.
        assertEquals(2, ask.count)
        assertFalse(ask.unknownOnly)
        assertTrue("nothing changes before the answer", e.enqueued.isEmpty())
        assertTrue(e.lines.any { it.contains("asked before removing (2 call") })
    }

    @Test fun `an old superseded original losing its last mark is not asked about, as the clean-up never takes it`() = runBlocking {
        val e = env().apply { supersededNames = setOf(old) }

        val out = MarkRemoval.Core(e, ConcurrentHashMap.newKeySet()).begin(MarkRemoval.Act.REMOVE_FROM_COLLECTION, "Work", setOf(old))

        assertEquals(MarkRemoval.Outcome.Started, out)
        assertEquals(listOf(setOf(old)), e.enqueued)
    }

    @Test fun `with every clean-up off the removal starts at once`() = runBlocking {
        val e = env(rules(local = 0, cap = 0L))
        val out = MarkRemoval.Core(e, ConcurrentHashMap.newKeySet()).begin(MarkRemoval.Act.REMOVE_FROM_COLLECTION, "Work", setOf(old))

        assertEquals(MarkRemoval.Outcome.Started, out)
        assertEquals(listOf(setOf(old)), e.enqueued)
    }

    @Test fun `deleting a collection judges every call carrying it`() = runBlocking {
        val e = env()
        val out = MarkRemoval.Core(e, ConcurrentHashMap.newKeySet()).begin(MarkRemoval.Act.DELETE_COLLECTION, "Family", emptySet())

        // Only keepsTag carries Family, and it keeps Work: nothing at risk.
        assertEquals(MarkRemoval.Outcome.Started, out)
        assertEquals(listOf(setOf(keepsTag)), e.enqueued)
    }

    @Test fun `a second removal on a call still being saved is BUSY and changes nothing, and is judged again once saved`() = runBlocking {
        val e = env(rules(local = 0))
        val core = MarkRemoval.Core(e, ConcurrentHashMap.newKeySet())

        assertEquals(MarkRemoval.Outcome.Started, core.begin(MarkRemoval.Act.REMOVE_TAG, "Work", setOf(old)))
        assertEquals(MarkRemoval.Outcome.Busy, core.begin(MarkRemoval.Act.REMOVE_TAG, "Work", setOf(old, recent)))
        assertEquals("the busy call enqueued nothing", 1, e.enqueued.size)
        assertTrue(e.lines.any { it.contains("still being saved") })

        e.pendingDone.single().invoke()
        assertEquals(MarkRemoval.Outcome.Started, core.begin(MarkRemoval.Act.REMOVE_TAG, "Work", setOf(old, recent)))
    }

    @Test fun `keep releases the held calls and remove anyway starts the removal`() = runBlocking {
        val e = env()
        val core = MarkRemoval.Core(e, ConcurrentHashMap.newKeySet())
        val ask = (core.begin(MarkRemoval.Act.REMOVE_TAG, "Work", setOf(old)) as MarkRemoval.Outcome.Asking).ask

        core.keep(ask)
        val again = (core.begin(MarkRemoval.Act.REMOVE_TAG, "Work", setOf(old)) as MarkRemoval.Outcome.Asking).ask
        core.confirm(again)

        assertEquals(listOf(setOf(old)), e.enqueued)
    }

    @Test fun `the cap is worked out once with every losing call unprotected, as the sweep will`() {
        // Oldest first: filler (unmarked) then a, then b. Total 1200, cap 1000 less 300 headroom = 700: the sweep takes the filler
        // and a, and stops. Judged one at a time with the other still protected, b would be asked about too.
        val a = call(7)
        val b = call(8)
        val filler = call(9)
        val newest = "20260801_101010.000+0200_in_0509999999.ogg"
        val catalogue = listOf(row(filler, 10.0, 300L), row(a, 3.0, 300L), row(b, 2.0, 300L), row(newest, 0.5, 300L))
        val members = listOf(UnstarRisk.Member(a, null, listOf(now - 3 * day)), UnstarRisk.Member(b, null, listOf(now - 2 * day)))

        val v = UnstarRisk.judgeMany(members, catalogue, setOf(a, b), rules(local = 0, cap = 1000L), now, now)

        assertEquals(Kind.ASK, v[a]?.kind)
        assertEquals(Kind.SAFE, v[b]?.kind)
    }

    private class StarEnv(val tags: Set<String>, val now: Long) : UnstarGuard.Env {
        val removed = mutableListOf<String>()
        override suspend fun rules() = UnstarRisk.Rules(30, 0, 0L, StorageTarget.LOCAL, AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE, emptySet())
        override suspend fun catalogue() = listOf(RecordingEntry(NAME, "content://dev/x", null, 100L, null, 0L, origin = RecordingOrigin.RECORDED))
        override suspend fun starred(): Set<String> = setOf(NAME)
        override suspend fun tagsOf(displayName: String) = tags
        override fun now() = now
        override fun cleanupHour() = 3
        override fun cleanupMinute() = 0
        override suspend fun addStar(displayName: String) {}
        override suspend fun removeStar(displayName: String) { removed += displayName }
        override fun record(line: SafeLine) {}
        override fun debug(message: String) {}
    }

    private fun subject() = UnstarGuard.Subject(NAME, "Dana", now - 90 * day, now - 90 * day)

    @Test fun `unstarring an old call that is still in a collection does not ask - the collection keeps it`() = runBlocking {
        val e = StarEnv(setOf("Work"), now)
        assertNull(UnstarGuard.Core(e).toggle(subject(), currentlyStarred = true))
        assertEquals(listOf(NAME), e.removed)
    }

    @Test fun `unstarring an old call in no collection still asks`() = runBlocking {
        val e = StarEnv(emptySet(), now)
        assertTrue(UnstarGuard.Core(e).toggle(subject(), currentlyStarred = true) != null)
        assertTrue(e.removed.isEmpty())
    }

    private companion object {
        const val NAME = "20260804_101010.123+0300_in_5551234.ogg"
    }
}
