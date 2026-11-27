/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * G12-B0 (design §3.8 step 5; security R3-1, R4-5, R5-3; brief correction 8). The redactor runs on every AppLogger and
 * always-on write, so it has a cost budget: a typical line scales linearly (8 KB over 2 KB at most about 6x; the absolute
 * JVM time is only logged, the device numbers come from RedactionDeviceTest on cv-a16). And it is linear: doubling an adversarial input
 * at most 2.5x its time (fastest of 7 runs on the JVM; the device test takes the median of 5), from 2 KB up, through
 * the matching stage with the cap bypassed.
 */
class RedactionCostTest {

    private val typical = "2026-11-27 14:05:33.123 [I] CV:Recorder: end-of-call duration probe end (direct): " +
        "stamp=20261110101010000.ogg elapsed=12ms result=97627ms, pid 4242, from +972 54-455-7278 via Kfir.local"

    /**
     * Timing on a shared Mac means nothing when other sessions' emulators load it far past its cores (load 27 seen in
     * round 3): the test is then SKIPPED, visibly, rather than passed or failed on noise. RedactionDeviceTest is the
     * real measure.
     */
    private fun assumeQuietMachine() {
        val os = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        val perCore = os.systemLoadAverage / os.availableProcessors
        Assume.assumeTrue("machine too loaded to time (load per core ${"%.1f".format(perCore)})", perCore < MAX_LOAD_PER_CORE)
    }

    /**
     * Cost is asserted as scaling, not wall-clock: an 8 KB line of typical text takes at most about 6x a 2 KB one
     * (linear is 4x), median of 7 runs, so a quadratic blow-up fails whatever the machine load. The absolute per-line
     * time is only logged.
     */
    @Test
    fun aTypicalLineScalesLinearlyWithItsLength() {
        val small = build(typical + " ", 2 * 1024)
        val large = build(typical + " ", 8 * 1024)
        fun run(text: String) = Redaction.matchStage(text, Redaction.Target.EXPORT, RedactionAsserts.SALT)
        repeat(300) { run(small); run(large) } // warm up the JIT
        fun medianNanos(text: String): Long = (1..7).map { val t = System.nanoTime(); run(text); System.nanoTime() - t }.sorted()[3]
        val smallNs = medianNanos(small)
        val largeNs = medianNanos(large)
        val line = typical.take(200)
        val started = System.nanoTime()
        repeat(1_000) { Redaction.clean(line, Redaction.Target.EXPORT, RedactionAsserts.SALT) }
        println("RedactionCostTest: ${"%.4f".format((System.nanoTime() - started) / 1e6 / 1_000)} ms per 200-character line (JVM, logged only)")
        println("RedactionCostTest: 2 KB=${smallNs / 1000} us, 8 KB=${largeNs / 1000} us, ratio ${"%.2f".format(largeNs.toDouble() / smallNs)}")
        assertTrue("8 KB took ${largeNs}ns after 2 KB took ${smallNs}ns", largeNs <= smallNs * MAX_8KB_OVER_2KB)
    }

    @Test
    fun theMatchingStageIsLinearOnAdversarialInputs() {
        assumeQuietMachine()
        ADVERSARIAL.forEach { (name, unit) ->
            val times = SIZES.map { size -> fastestNanos { Redaction.matchStage(build(unit, size), Redaction.Target.EXPORT, RedactionAsserts.SALT) } }
            println("RedactionCostTest scaling $name: " + SIZES.zip(times).joinToString { (s, t) -> "${s / 1024} KB=${t / 1000} us" })
            times.zipWithNext().forEach { (a, b) -> assertTrue("$name: ${b}ns after ${a}ns", b <= a * 2.5 + 200_000) }
        }
    }

    companion object {
        val SIZES = listOf(2 * 1024, 4 * 1024, 8 * 1024)
        const val MAX_LOAD_PER_CORE = 1.5
        const val MAX_8KB_OVER_2KB = 6.0

        val ADVERSARIAL = listOf(
            "dash-digits" to "0-", "space-digits" to "0 ", "dotted" to "a.", "primary" to "primary:", "hex" to "a1",
            "trunk" to "+972 (0)", "mac-ish" to "aa:", "host-ish" to "x.local.", "kspan" to "k:0", "stamp" to "stamp=2",
        )

        fun build(unit: String, size: Int): String = buildString { while (length < size) append(unit) }.take(size)

        /** The fastest of 7 timed runs after 3 warm-ups: on a shared machine the minimum is the stable estimate. */
        fun fastestNanos(block: () -> Unit): Long {
            repeat(3) { block() }
            return (1..7).minOf { val t = System.nanoTime(); block(); System.nanoTime() - t }
        }
    }
}
