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

    @Test fun `the cached country is a guess with its source, unread is NONE, and it ages out after 24 h`() {
        val cache = NumberDataWarmup.CountryCache(ttlMs = NumberDataWarmup.COUNTRY_TTL_MS)
        assertEquals(HomeRegion(null, HomeRegion.Source.NONE), cache.read(nowMs = 5))
        cache.put(il, atMs = 1_000)
        assertEquals(il, cache.read(nowMs = 1_000 + NumberDataWarmup.COUNTRY_TTL_MS))
        assertEquals(HomeRegion(null, HomeRegion.Source.NONE), cache.read(nowMs = 1_001 + NumberDataWarmup.COUNTRY_TTL_MS))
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
}
