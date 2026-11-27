/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G11-A2 §8 `StampDaoTest` (L1): "a re-stamp of `(name, kind)` gets a higher `id`; the migrated schema validates against Room."
 * (The migrated schema's validation is in TranscriptMigration14to15Test, which opens a migrated v14 file through Room.)
 * Its own in-memory database, closed in teardown.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StampDaoTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: TranscriptDatabase
    private val dao get() = db.textDeleteDao()

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(context, TranscriptDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun close() = db.close()

    @Test
    fun `a re-stamp of the same name and kind gets a NEW, higher id and stays one row`() = runBlocking {
        val first = dao.stamp("a.ogg", TextKind.TRANSCRIPT, now = 100L)
        val other = dao.stamp("b.ogg", TextKind.TRANSCRIPT, now = 100L)
        val again = dao.stamp("a.ogg", TextKind.TRANSCRIPT, now = 50L) // an earlier wall clock changes nothing (L3)

        assertTrue("REPLACE must hand out a higher id ($first, $other, $again)", again > other && other > first)
        assertEquals(again, dao.newestId("a.ogg", TextKind.TRANSCRIPT))
        assertEquals(1, dao.stampsFor("a.ogg").size)
        assertEquals(again, dao.maxId())
    }

    @Test
    fun `stamps are kind-scoped`() = runBlocking {
        val t = dao.stamp("a.ogg", TextKind.TRANSCRIPT, 1L)
        assertNull(dao.newestId("a.ogg", TextKind.SUMMARY))
        val s = dao.stamp("a.ogg", TextKind.SUMMARY, 1L)

        assertEquals(t, dao.newestId("a.ogg", TextKind.TRANSCRIPT))
        assertEquals(s, dao.newestId("a.ogg", TextKind.SUMMARY))
    }

    @Test
    fun `an id is never reused after a prune (AUTOINCREMENT)`() = runBlocking {
        dao.stamp("a.ogg", TextKind.TRANSCRIPT, now = 1L)
        val newest = dao.stamp("b.ogg", TextKind.TRANSCRIPT, now = 1L)
        assertEquals(2, dao.pruneOlderThan(cutoff = 2L))
        assertNull(dao.maxId())

        val next = dao.stamp("c.ogg", TextKind.SUMMARY, now = 3L)
        assertTrue("a pruned id came back ($next <= $newest)", next > newest)
    }

    @Test
    fun `the prune goes by age only`() = runBlocking {
        dao.stamp("old.ogg", TextKind.TRANSCRIPT, now = 10L)
        val young = dao.stamp("young.ogg", TextKind.TRANSCRIPT, now = 1_000L)

        assertEquals(1, dao.pruneOlderThan(cutoff = 500L))
        assertEquals(young, dao.maxId())
    }

    @Test
    fun `a dirty mark rises on every new mark, and clears only while unchanged`() = runBlocking {
        dao.markDirty("a.ogg", now = 100L)
        val first = dao.dirty("a.ogg")!!.since
        dao.markDirty("a.ogg", now = 100L) // the same millisecond, or a clock set back, still rises
        val second = dao.dirty("a.ogg")!!.since

        assertTrue(second > first)
        assertEquals("a worker that read the old mark must not clear the new one", 0, dao.clearDirtyIf("a.ogg", first))
        assertEquals(1, dao.countFailedRun("a.ogg", second))
        assertEquals(1, dao.dirty("a.ogg")!!.attempts)
        assertEquals(1, dao.clearDirtyIf("a.ogg", second))
        assertEquals(0, dao.dirtyCount())
    }
}
