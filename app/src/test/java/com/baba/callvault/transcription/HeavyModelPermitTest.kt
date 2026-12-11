/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** G10 §2.3 / §11 HeavyModelPermitTest (#378). */
class HeavyModelPermitTest {

    private val hooks = mutableListOf<() -> Unit>()

    @After fun tearDown() { hooks.forEach(HeavyModelPermit::removeReleaseHook) }

    private fun token(kind: RunKind = RunKind.TAP, name: String = "a.ogg") = RunToken(kind, name, RunEngine.ON_DEVICE)

    @Test
    fun `the holder is set from acquire, before the block's first line, and cleared after`() = runBlocking {
        val t = token()
        var seen: RunToken? = null

        HeavyModelPermit.withPermit(t) { seen = HeavyModelPermit.holder.value }

        assertSame(t, seen)
        assertNull(HeavyModelPermit.holder.value)
    }

    @Test
    fun `waiters are served first come, first served`() = runBlocking {
        val order = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val first = launch(Dispatchers.Default) { HeavyModelPermit.withPermit(token(name = "1")) { gate.await(); order += "1" } }
        while (!HeavyModelPermit.isHeld) delay(5)
        val waiters = (2..6).map { n ->
            launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                HeavyModelPermit.withPermit(token(name = "$n")) { order += "$n" }
            }.also { delay(20) }
        }
        gate.complete(Unit)
        withTimeout(5_000) { first.join(); waiters.forEach { it.join() } }

        assertEquals(listOf("1", "2", "3", "4", "5", "6"), order)
    }

    @Test
    fun `a cancel while waiting releases nothing and fires no hook`() = runBlocking {
        var released = 0
        val hook = { released++; Unit }.also { HeavyModelPermit.addReleaseHook(it); hooks += it }
        val holding = CompletableDeferred<Unit>()
        val holder = token(name = "holder")
        val a = launch(Dispatchers.Default) { HeavyModelPermit.withPermit(holder) { holding.await() } }
        while (!HeavyModelPermit.isHeld) delay(5)
        val waiter = launch(Dispatchers.Default) { HeavyModelPermit.withPermit(token(name = "w")) { } }
        delay(50)

        waiter.cancelAndJoin()

        assertSame("the waiter's cancel released the holder's permit", holder, HeavyModelPermit.holder.value)
        assertEquals(0, released)
        holding.complete(Unit)
        a.join()
        assertEquals(1, released)
    }

    @Test
    fun `the permit is released exactly once when the block throws`() = runBlocking {
        var released = 0
        val hook = { released++; Unit }.also { HeavyModelPermit.addReleaseHook(it); hooks += it }

        runCatching { HeavyModelPermit.withPermit(token()) { error("decode failed") } }

        assertEquals(1, released)
        assertFalse(HeavyModelPermit.isHeld)
        HeavyModelPermit.withPermit(token()) { } // and it can be taken again
        assertEquals(2, released)
    }

    @Test
    fun `a hook that throws does not break the release`() = runBlocking {
        val hook = { error("kick failed") }.also { HeavyModelPermit.addReleaseHook(it); hooks += it }

        HeavyModelPermit.withPermit(token()) { }

        assertFalse(HeavyModelPermit.isHeld)
    }

    @Test
    fun `the holder is compared by token, not by its log-safe name`() = runBlocking {
        // Two recordings with no timestamp share CallEndLog.safeName "?.ogg"; only identity tells them apart (M2).
        val a = token(name = "Mum.ogg")
        val b = token(name = "Dad.ogg")

        HeavyModelPermit.withPermit(a) {
            assertTrue(HeavyModelPermit.isHeldBy(a))
            assertFalse(HeavyModelPermit.isHeldBy(b))
            assertTrue(runCatching { HeavyModelPermit.assertHeldBy(b) }.isFailure)
        }
    }

    @Test
    fun `tryAcquire is one atomic check and take`() = runBlocking {
        val a = token(name = "a")
        val b = token(name = "b")

        assertTrue(HeavyModelPermit.tryAcquire(a))
        assertFalse("a second run took a held permit", HeavyModelPermit.tryAcquire(b))
        HeavyModelPermit.release(a)
        assertTrue(HeavyModelPermit.tryAcquire(b))
        HeavyModelPermit.release(b)
        assertFalse(HeavyModelPermit.isHeld)
    }

    @Test
    fun `assertHeldBy fails fast outside the permit`() {
        assertTrue(runCatching { HeavyModelPermit.assertHeldBy(token()) }.isFailure)
    }

    @Test
    fun `the lock-order scan trips on a gate taken before the permit is asserted`() {
        val bad = """
            fun load() {
                NativeBackendGate.shared.ensureLoaded("whisper") { }
                HeavyModelPermit.assertHeldBy(token)
            }
        """.trimIndent()
        val good = """
            fun load() {
                HeavyModelPermit.assertHeldBy(token)
                NativeBackendGate.shared.ensureLoaded("whisper") { }
            }
        """.trimIndent()
        val permitInsideGate = """
            HeavyModelPermit.assertHeldBy(token)
            NativeBackendGate.shared.ensureLoaded("x") { HeavyModelPermit.withPermit(t) { } }
        """.trimIndent()

        assertEquals(1, LockOrderScan.violations(bad).size)
        assertEquals(0, LockOrderScan.violations(good).size)
        assertEquals(1, LockOrderScan.violations(permitInsideGate).size)
    }
}

/**
 * The source scan behind the lock order (G10 §2.3): every `NativeBackendGate.shared.ensureLoaded(` must come after a
 * `HeavyModelPermit.assertHeldBy(` in the same file, and the permit is never taken inside the gate's block.
 */
object LockOrderScan {
    private const val GATE = "NativeBackendGate.shared.ensureLoaded("
    private const val ASSERT = "HeavyModelPermit.assertHeldBy("

    fun violations(source: String): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        while (true) {
            val at = source.indexOf(GATE, from)
            if (at < 0) break
            val assertAt = source.lastIndexOf(ASSERT, at)
            if (assertAt < 0) out += "gate at offset $at is not preceded by a permit assertion"
            val lineEnd = source.indexOf('\n', at).let { if (it < 0) source.length else it }
            if (source.substring(at, lineEnd).contains("HeavyModelPermit.withPermit")) out += "permit taken inside the gate at offset $at"
            from = at + GATE.length
        }
        return out
    }
}
