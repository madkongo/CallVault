package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G02-D2 slice (a), M7 / R5-M2: what resets and when. */
class TakeoverStateTest {

    @Test
    fun `the first delivery of a call opens, grows the generation and clears the last call's token and ids`() {
        val s = TakeoverState()
        s.noteSession(5); s.takenOverToken.set(9L)
        assertTrue(s.onDelivery())
        assertTrue(s.handoffOpen.get())
        assertEquals(1L, s.handoffGen.get())
        assertEquals(0L, s.takenOverToken.get())
        assertTrue(s.sessionsSnapshot().isEmpty())
    }

    @Test
    fun `a re-arm only adds ids and keeps the token and the generation`() {
        val s = TakeoverState(); s.onDelivery(); s.noteSession(1)
        s.takenOverToken.set(4L)
        assertFalse("a re-arm is not the first delivery", s.onDelivery())
        s.noteSession(2)
        assertEquals(setOf(1, 2), s.sessionsSnapshot())
        assertEquals(4L, s.takenOverToken.get())
        assertEquals(1L, s.handoffGen.get())
    }

    @Test
    fun `a stop closes, grows the generation, clears ids and token, and leaves busy alone (L4)`() {
        val s = TakeoverState(); s.onDelivery(); s.noteSession(1); s.takenOverToken.set(3L); s.takeoverBusy.set(true)
        assertTrue(s.onStop())
        assertFalse(s.handoffOpen.get())
        assertEquals(2L, s.handoffGen.get())
        assertEquals(0L, s.takenOverToken.get())
        assertTrue(s.sessionsSnapshot().isEmpty())
        assertTrue(s.takeoverBusy.get())
        assertFalse("a second stop did not close anything", s.onStop())
    }

    @Test
    fun `an app death without a stop does not refuse the next call, which has a new token and a new first delivery`() {
        val s = TakeoverState(); s.onDelivery(); s.takenOverToken.set(7L)
        s.onStop() // the next call's stop, or the stray release
        s.onDelivery()
        assertEquals(0L, s.takenOverToken.get())
    }

    @Test
    fun `a session id of 0 or below is never recorded`() {
        val s = TakeoverState(); s.noteSession(-1); s.noteSession(0)
        assertTrue(s.sessionsSnapshot().isEmpty())
    }

    // ---- round 2, Kotlin M3: a late ask of an earlier call ----

    private fun tokenAt(ms: Long) = (ms shl TakeoverTokenTime.COUNTER_BITS) or 1L

    @Test
    fun `a token made before the previous call's first delivery is stale, one made after it is not`() {
        var now = 1_000L
        val s = TakeoverState { now }
        s.onDelivery() // call A is delivered at 1000
        val tokenA = tokenAt(900) // A's hooks were built just before
        assertFalse("nothing earlier exists yet", s.isStaleToken(tokenA))
        s.onStop()
        now = 5_000L
        val tokenB = tokenAt(4_000) // B's hooks were built after A's delivery
        s.onDelivery() // call B is delivered at 5000
        assertTrue("A's late ask is stale against B", s.isStaleToken(tokenA))
        assertFalse("B's own ask is fine", s.isStaleToken(tokenB))
    }

    @Test
    fun `a re-arm is not a new call, so it moves nothing`() {
        var now = 1_000L
        val s = TakeoverState { now }
        s.onDelivery(); now = 2_000L; s.onDelivery() // a re-arm
        s.onStop(); now = 3_000L; s.onDelivery() // the next call
        assertTrue(s.isStaleToken(tokenAt(900)))
        assertFalse(s.isStaleToken(tokenAt(2_500)))
    }
}
