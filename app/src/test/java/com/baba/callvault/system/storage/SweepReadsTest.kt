/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.userdata.FakeSidecarFolderIo
import com.baba.callvault.data.userdata.UserBlock
import com.baba.callvault.data.userdata.UserBlockFormat
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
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
 * BabApps #431 round 2, H2: what the sweep's keep rule costs on a big library with details on. 4000 calls in each of two folders
 * (Both mode), every one expired. A sidecar that has not been read is protected, a read one is cached by its last-modified, and
 * the reads rotate, so every call is checked within a few nights without any night reading everything.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SweepReadsTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val device = "content://fake.docs/tree/primary%3ARec"
    private val drive = "content://fake.drive/tree/drive%3ARec"
    private val day = 24L * 60 * 60 * 1000
    private val calls = 4000
    private lateinit var io: FakeSidecarFolderIo
    private fun name(i: Int) = "call-%04d.ogg".format(i)
    private fun json(i: Int) = "call-%04d.json".format(i)

    @Before
    fun setUp() {
        io = FakeSidecarFolderIo()
        DurableKeep.ioFactory = { io }
        listOf(device, drive).forEach { f ->
            repeat(calls) { i ->
                io.put(f, name(i), "audio")
                // details on: a BCR file with no user block
                io.put(f, json(i), """{"timestamp_unix_ms":$i,"callvault":{"version":1}}""")
            }
        }
        AppPreferences(context).apply { setRecordingFolderUri(Uri.parse(device)); setDriveFolderUri(Uri.parse(drive)) }
    }

    @After
    fun tearDown() {
        DurableKeep.ioFactory = { com.baba.callvault.data.userdata.SafSidecarFolderIo(it) }
        AppPreferences(context).apply { setRecordingFolderUri(null); setDriveFolderUri(null) }
    }

    @Test
    fun `every call is checked within a few nights, no night reads everything, and an unread call is never deletable`() = runBlocking {
        val checked = HashSet<String>()
        var nights = 0
        val readsPerNight = mutableListOf<Int>()
        while (checked.size < calls * 2 && nights < 12) {
            nights++
            val before = io.reads
            val now = nights * day + 1
            val keeps = listOf(device, drive).map { it to DurableKeep.load(context, Uri.parse(it), now = now)!! }
            readsPerNight += io.reads - before
            keeps.forEach { (folder, keep) ->
                repeat(calls) { i ->
                    val protected = keep.protects(name(i), 100L) { null }
                    if (!protected) checked += "$folder|$i"
                }
            }
        }
        println("SWEEP-READS nights=$nights readsPerNight=$readsPerNight")
        assertEquals("every call, in both folders, was checked", calls * 2, checked.size)
        assertTrue("within 10 nights (took $nights)", nights <= 10)
        assertTrue("no night read everything: $readsPerNight", readsPerNight.all { it < calls * 2 })
        assertFalse(readsPerNight.isEmpty())
    }

    @Test
    fun `a night reads only the candidates' sidecars, then none - and an unread candidate is protected`() = runBlocking {
        val candidates = (0 until 50).map { "call-%04d".format(it) }.toSet()
        val before = io.reads

        val first = DurableKeep.load(context, Uri.parse(device), now = day, readBases = candidates)!!

        assertEquals("50 candidates, 50 reads - not 4000", 50, io.reads - before)
        assertTrue(candidates.all { !first.protects("$it.ogg", 100L) { null } })
        // One that is a candidate but over the budget is protected until it has been read.
        val tight = DurableKeep.load(context, Uri.parse(drive), now = day, readBases = candidates, maxReads = 10)!!
        assertEquals("only 10 of the 50 could be read", 10, candidates.count { !tight.protects("$it.ogg", 100L) { null } })
        // The next night reads the rest first (they are the uncached ones) and nothing twice.
        val reads = io.reads
        val next = DurableKeep.load(context, Uri.parse(drive), now = 2 * day, readBases = candidates, maxReads = 10)!!
        assertEquals(10, io.reads - reads)
        assertEquals(20, candidates.count { !next.protects("$it.ogg", 100L) { null } })
        // A sidecar that changed (new last-modified) is read again; this folder's cache does not touch the other's.
        io.put(device, "call-0001.json", UserBlockFormat.write(null, UserBlock(null, true, emptyList(), 2, 0L)))
        val again = DurableKeep.load(context, Uri.parse(device), now = 3 * day, readBases = candidates)!!
        assertTrue("the starred file now protects its call", again.protects("call-0001.ogg", 100L) { null })
    }

    @Test
    fun `a tap on a star reads nothing from storage`() = runBlocking {
        val before = io.reads

        DurableKeep.load(context, Uri.parse(device), readBases = emptySet())

        assertEquals(0, io.reads - before)
    }
}
