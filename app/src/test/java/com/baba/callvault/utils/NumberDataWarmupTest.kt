/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.google.i18n.phonenumbers.PhoneNumberUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory

/**
 * G03-B r2, Kotlin M1 and brief-check corrections 1a/1e/1f: the number data is warmed once per process on IO, for the
 * home region AND every listed number's region; the country is cached with a 24 h age; a failed warm-up retries at
 * most 3 times with backoff.
 */
class NumberDataWarmupTest {

    private fun guardedUtil(opens: MutableList<String> = mutableListOf()) = PhoneNumberUtil.createInstance(
        NumberDataGuard.loader { file ->
            opens += file
            javaClass.getResourceAsStream("/com/google/i18n/phonenumbers/data/$file")!!
        },
    )

    private val il = HomeRegion("IL", HomeRegion.Source.SIM)

    @Test fun `once it succeeded, a later request is a no-op flag check`() {
        val once = NumberDataWarmup.Once(longArrayOf(1_000, 4_000))
        assertTrue(once.tryStart())
        assertFalse("not while running", once.tryStart())
        once.succeeded()
        assertFalse(once.tryStart())
        assertFalse(once.tryStart())
        assertTrue(once.isDone)
    }

    @Test fun `a failed warm-up retries at most 3 times with growing backoff, then gives up`() {
        val once = NumberDataWarmup.Once(longArrayOf(1_000, 4_000))
        assertTrue(once.tryStart()); assertEquals(1_000L, once.failed())
        assertTrue(once.tryStart()); assertEquals(4_000L, once.failed())
        assertTrue(once.tryStart()); assertNull("third failure: no more tries", once.failed())
        assertFalse(once.tryStart())
        assertFalse(once.isDone)
    }

    @Test fun `a re-check asked for before the warm-up runs once when it succeeds, and at once afterwards`() {
        val once = NumberDataWarmup.Once(longArrayOf(1_000, 4_000))
        val ran = mutableListOf<String>()
        assertFalse(once.whenDone { ran += "early" })
        assertTrue(once.tryStart())
        once.succeeded().forEach { it() }
        assertEquals(listOf("early"), ran)
        assertTrue("already warm: the caller runs it now", once.whenDone { ran += "late" })
        assertTrue(once.succeeded().isEmpty())
    }

    @Test fun `when the warm-up gives up, the queued re-checks are dropped and the call stays recorded`() {
        val once = NumberDataWarmup.Once(longArrayOf(1_000, 4_000))
        assertFalse(once.whenDone { error("must not run") })
        repeat(3) { assertTrue(once.tryStart()); once.failed() }
        assertEquals(1, once.droppedOnGiveUp())
    }

    @Test fun `a country read from the SIM is fresh for 24 h, then the last known one is used as a guess (r3 M2)`() {
        val cache = NumberDataWarmup.CountryCache()
        assertEquals(HomeRegion(null, HomeRegion.Source.NONE), cache.read(nowMs = 5))
        assertTrue("never read: a refresh is wanted", cache.isStale(nowMs = 5))
        cache.put(il, atMs = 1_000)
        assertEquals(il, cache.read(nowMs = 1_000 + NumberDataWarmup.COUNTRY_TTL_MS))
        assertFalse(cache.isStale(nowMs = 1_000 + NumberDataWarmup.COUNTRY_TTL_MS))
        val at25h = 1_000 + 25L * 60 * 60 * 1000
        assertTrue("25 h old: a refresh is wanted", cache.isStale(at25h))
        assertEquals(HomeRegion("IL", HomeRegion.Source.STALE), cache.read(at25h))
    }

    @Test fun `a stale country is only a guess, so it never gives DIFFERENT for a national side (r3 M2)`() {
        val stale = NumberDataWarmup.CountryCache().apply { put(il, atMs = 0) }.read(nowMs = 25L * 60 * 60 * 1000)
        assertFalse(stale.isReading)
        assertEquals(
            NumberMatch.Result.UNSURE,
            NumberMatch.match(PhoneNumberUtil.getInstance(), "0500000000", "+12125551234", stale).result,
        )
    }

    @Test fun `a guessed country (locale, or read before the SIM is ready) expires after 5 minutes (r3 B2-1)`() {
        val cache = NumberDataWarmup.CountryCache()
        cache.put(HomeRegion("US", HomeRegion.Source.LOCALE), atMs = 0)
        assertFalse(cache.isStale(NumberDataWarmup.GUESS_TTL_MS))
        assertTrue(cache.isStale(NumberDataWarmup.GUESS_TTL_MS + 1))
        assertFalse(cache.read(NumberDataWarmup.GUESS_TTL_MS + 1).isReading)
    }

    @Test fun `a request does work only when not warm, a region is cold, or the country is stale (r3 M2)`() {
        assertFalse(NumberDataWarmup.needsWork(done = true, hasCold = false, countryStale = false))
        assertTrue(NumberDataWarmup.needsWork(done = true, hasCold = false, countryStale = true))
        assertTrue(NumberDataWarmup.needsWork(done = true, hasCold = true, countryStale = false))
        assertTrue(NumberDataWarmup.needsWork(done = false, hasCold = false, countryStale = false))
    }

    @Test fun `warming also compiles the home region's national-number parsing (r3 L3)`() {
        val util = guardedUtil()
        NumberDataWarmup.warmWith(util, il, emptyList(), emptySet())
        val a = NumberDataGuard.withoutLoading { NumberMatch.match(util, "050-000 0000", "+972500000000", il) }
        assertFalse(a.cold)
        assertEquals(NumberMatch.Result.SAME, a.result)
    }

    @Test fun `warming loads the home region and every listed number's region, so a no-load match is not cold`() {
        val util = guardedUtil()
        NumberDataWarmup.warmWith(util, il, listOf("+447911123456", "050-000 0000", "+1 212 555 1234"), coldFiles = emptySet())
        for ((listed, caller) in listOf("+447911123456" to "+447911123456", "050-000 0000" to "+972500000000", "+12125551234" to "+12125551234")) {
            val a = NumberDataGuard.withoutLoading { NumberMatch.match(util, listed, caller, il) }
            assertFalse("$listed cold after the warm-up", a.cold)
            assertEquals(NumberMatch.Result.SAME, a.result)
        }
    }

    @Test fun `a region queued by a cold miss is warmed too`() {
        val util = guardedUtil()
        NumberDataGuard.drainCold()
        val cold = NumberDataGuard.withoutLoading { NumberMatch.match(util, "+33612345678", "+33612345678", il) }
        assertTrue(cold.cold)
        NumberDataWarmup.warmWith(util, il, emptyList(), coldFiles = NumberDataGuard.drainCold())
        assertFalse(NumberDataGuard.withoutLoading { NumberMatch.match(util, "+33612345678", "+33612345678", il) }.cold)
    }

    /** 📐 The cost the owner asked about, measured on this JVM (not a phone): printed for the report. */
    @Test fun `the warm-up cost is small and measured`() {
        val util = guardedUtil()
        val bean = ManagementFactory.getThreadMXBean()
        val rt = Runtime.getRuntime()
        System.gc()
        val heap0 = rt.totalMemory() - rt.freeMemory()
        val cpu0 = bean.currentThreadCpuTime
        val wall0 = System.nanoTime()
        val n = NumberDataWarmup.warmWith(
            util, il, listOf("+447911123456", "050-000 0000", "+12125551234", "03-1234567", "+33612345678"), emptySet(),
        )
        val cpuMs = (bean.currentThreadCpuTime - cpu0) / 1_000_000
        val wallMs = (System.nanoTime() - wall0) / 1_000_000
        val heapKb = (rt.totalMemory() - rt.freeMemory() - heap0) / 1024
        println("WARMUP_COST regions=$n cpuMs=$cpuMs wallMs=$wallMs heapDeltaKb=$heapKb")
        assertTrue("warm-up took ${wallMs} ms", wallMs < 5_000)
    }

    /** Row 39 (BabApps #528): many requests while the data is stale or cold queue ONE IO refresh, not one each. */
    @Test fun `rapid requests while stale queue one IO refresh`() {
        val queued = mutableListOf<Runnable>()
        val app = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
        }
        NumberDataWarmup.ioForTest = java.util.concurrent.Executor { queued += it }
        NumberDataWarmup.resetQueuedForTest()
        try {
            repeat(50) { NumberDataWarmup.request(app) }
            assertEquals(1, queued.size)
        } finally {
            NumberDataWarmup.ioForTest = null
            NumberDataWarmup.resetQueuedForTest()
        }
    }

    @Test fun `an executor that refuses the refresh does not leave later requests blocked`() {
        val app = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
        }
        var refuse = true
        val queued = mutableListOf<Runnable>()
        NumberDataWarmup.ioForTest = java.util.concurrent.Executor { if (refuse) throw java.util.concurrent.RejectedExecutionException("full") else queued += it }
        NumberDataWarmup.resetQueuedForTest()
        try {
            runCatching { NumberDataWarmup.request(app) }
            refuse = false
            NumberDataWarmup.request(app)
            assertEquals(1, queued.size)
        } finally {
            NumberDataWarmup.ioForTest = null
            NumberDataWarmup.resetQueuedForTest()
        }
    }
}
