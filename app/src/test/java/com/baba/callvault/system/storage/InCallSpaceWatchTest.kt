/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * G16 §5.2 (M7, M8), `InCallSpaceWatchTest` of §7: started at capture start; no tick after stop or onDestroy; at most one allocate per
 * 5 min; the minimum tracked per session. The ticker is driven by hand; the RecordingForegroundService wiring is read from its source.
 */
class InCallSpaceWatchTest {

    private val mb = 1024L * 1024
    private var now = 0L
    private var free = 500 * mb
    private var reads = 0
    private var allocations = 0
    private var warnings = 0
    private val lines = ArrayList<String>()

    private inner class HandTicker : InCallSpaceWatch.Ticker {
        val tasks = ArrayList<Pair<() -> Unit, BooleanArray>>()
        var shut = false
        override fun every(intervalMs: Long, task: () -> Unit): () -> Unit {
            check(!shut) { "scheduled after shutdown" }
            assertEquals(InCallSpaceWatch.INTERVAL_MS, intervalMs)
            val cancelled = booleanArrayOf(false)
            tasks += task to cancelled
            return { cancelled[0] = true }
        }
        var refuseOnce = false
        override fun once(task: () -> Unit): Boolean { if (shut || refuseOnce) return false; task(); return true }
        override fun shutdown() { shut = true }
        /** Fires every scheduled task that is not cancelled, as the executor would. */
        fun fire() = tasks.filter { !it.second[0] }.forEach { it.first() }
        /** Fires a task even if cancelled: a tick already queued when stop() ran. */
        fun fireAll() = tasks.forEach { it.first() }
    }

    private val ticker = HandTicker()
    private val watch = InCallSpaceWatch(
        ticker, freeBytes = { reads++; free }, freeCache = { allocations++ }, warn = { warnings++ }, log = { lines += it.render() }, elapsed = { now },
    )

    @Test
    fun `start schedules the 30 s watch for that session`() {
        watch.start(7L)
        assertEquals(1, ticker.tasks.size)
        ticker.fire()
        assertEquals(1, reads)
        assertEquals(500 * mb, watch.minFreeBytes(7L))
    }

    @Test
    fun `no tick reads anything after stop, even one already queued`() {
        watch.start(1L)
        ticker.fire()
        watch.stop()
        val before = reads
        ticker.fireAll()
        assertEquals(before, reads)
    }

    @Test
    fun `after onDestroy's shutdown nothing is scheduled again`() {
        watch.start(1L)
        watch.stop()
        watch.shutdown()
        assertTrue(ticker.shut)
        watch.start(2L) // a late start after onDestroy must not throw or schedule
        assertEquals(1, ticker.tasks.size)
    }

    @Test
    fun `below twice the cut-short line it frees cache at most once per 5 min, and warns each low tick`() {
        free = InCallSpaceWatch.LOW_BYTES - 1
        watch.start(1L)
        for (t in 0..12) { now = t * InCallSpaceWatch.INTERVAL_MS; ticker.fire() } // 0 .. 6 min
        assertEquals("at 0 and 5 min", 2, allocations)
        assertEquals(13, warnings)
    }

    @Test
    fun `above the low line it neither frees nor warns`() {
        free = InCallSpaceWatch.LOW_BYTES
        watch.start(1L)
        ticker.fire()
        assertEquals(0, allocations)
        assertEquals(0, warnings)
    }

    @Test
    fun `the minimum is per session, and a stale session's tick changes nothing`() {
        watch.start(1L)
        free = 30 * mb; ticker.fire()
        free = 300 * mb; ticker.fire()
        assertEquals(30 * mb, watch.minFreeBytes(1L))
        watch.stop()
        watch.start(2L)
        ticker.fireAll() // session 1's cancelled tick runs late, then session 2's
        assertEquals(300 * mb, watch.minFreeBytes(2L))
        assertNull("the old session's minimum is not kept", watch.minFreeBytes(1L))
    }

    @Test
    fun `an unreadable free space is not a minimum, and the stop line says how many ticks could not read`() {
        free = -1L
        watch.start(3L)
        ticker.fire()
        assertNull(watch.minFreeBytes(3L))
        watch.stop()
        assertEquals(listOf("in-call free space: session=3 min=unknown ticks=1 unreadable=1 freed=0"), lines)
    }

    @Test
    fun `the session line is written even when the ticker can no longer run it (onDestroy cancelled the scope first)`() {
        watch.start(4L)
        ticker.fire()
        ticker.refuseOnce = true
        watch.shutdown()
        assertEquals(1, lines.size)
        assertTrue(lines.single(), lines.single().startsWith("in-call free space: session=4 min=500 MB ticks=1"))
    }

    @Test
    fun `the watch runs on the service's scope, with no thread of its own (round 2, M3)`() {
        val src = G16dSource.text("system/storage/InCallSpaceWatch.kt")
        assertTrue(!src.contains("Executors.") && !src.contains("Thread("))
        assertTrue(src.contains("Dispatchers.IO"))
        assertTrue(G16dSource.body("services/recording/RecordingForegroundService.kt", "override fun onCreate()").contains("InCallSpaceWatch.forService(applicationContext, serviceScope)"))
    }

    @Test
    fun `freeing cached data caps the request, says before and after, and keeps the warning on IOException`() {
        var vol = 50 * mb
        val volume = object : CacheFreeing.Volume {
            var refuse = false
            override fun allocatable() = 120 * mb
            override fun allocate(bytes: Long) { if (refuse) throw IOException("no"); assertEquals(120 * mb, bytes); vol = bytes }
            override fun free() = vol
        }
        assertEquals("free space: asked Android to free cached data: before=50 MB after=120 MB", CacheFreeing.run(volume, need = 300 * mb).render())
        vol = 50 * mb
        volume.refuse = true
        assertEquals("free space: Android could not free cached data (IOException): before=50 MB", CacheFreeing.run(volume, need = 300 * mb).render())
        vol = 130 * mb
        assertEquals("free space: no cached data to free: before=130 MB allocatable=120 MB", CacheFreeing.run(volume, need = 300 * mb).render())
    }

    @Test
    fun `the service owns the watch - created in onCreate, started at capture start, stopped at stop and onDestroy, shut down there`() {
        val rfs = "services/recording/RecordingForegroundService.kt"
        assertTrue(G16dSource.body(rfs, "override fun onCreate()").contains("InCallSpaceWatch.forService("))
        val start = G16dSource.body(rfs, "private fun startNewRecordingSession(")
        assertTrue(start.contains("spaceWatch?.start(serial)"))
        assertTrue("started after the free-space check is asked", start.indexOf("spaceWatch?.start(serial)") > start.indexOf("FreeSpaceMonitor.checkAsync("))
        assertTrue(G16dSource.body(rfs, "private fun stopRecordingSessionAndService(").contains("spaceWatch?.stop()"))
        val destroy = G16dSource.body(rfs, "override fun onDestroy()")
        assertTrue(destroy.contains("spaceWatch?.shutdown()"))
        assertTrue("shut down after the stop path ran", destroy.indexOf("spaceWatch?.shutdown()") > destroy.indexOf("stopRecordingSessionAndService(inline = true)"))
    }

    @Test
    fun `the call-start check frees cached data when low, off the call path`() {
        val check = G16dSource.body("system/storage/FreeSpaceMonitor.kt", "fun check(context: Context, logLine: Boolean)")
        assertTrue(check, check.contains("freeCachedData("))
    }
}
