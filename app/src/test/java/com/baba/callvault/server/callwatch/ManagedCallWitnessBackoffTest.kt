/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #569 r7, design D4 (T46): only an explicit refusal caches "none", a transport failure backs off and comes back, and the app uid has its
 * own back-off that never holds a Telecom read back. The witness is the production class; Telecom, the uid lookup and the clock are scripted.
 */
class ManagedCallWitnessBackoffTest {
    private var now = 0L
    private val calls = ArrayList<Long>()

    private fun witness(telecom: (Long) -> ManagedAnswer, appUid: () -> Int? = { 10_999 }, recorders: () -> List<ManagedCallWitness.AudioFact>? = { emptyList() }) =
        ManagedCallWitness(
            uid = 2000, managedCall = { calls += now; telecom(now) }, recorders = recorders, players = { emptyList() }, appUid = appUid, ownUid = 2000,
            cache = ManagedCallWitness.PkgCache(), backoff = TelecomBackoff(), clock = { now },
        )

    @Test
    fun `T46a a transport failure reads null for one second, then the managed answer is back with its package`() {
        val w = witness({ t -> if (t == 0L) ManagedAnswer.Transport("DeadObjectException") else ManagedAnswer.Value(true) })

        val first = w.read(needForeign = false)
        now = 500L
        val inside = w.read(needForeign = false)
        now = 1_000L
        val after = w.read(needForeign = false)

        assertNull(first.managed)
        assertEquals("retry", first.pkg)
        assertNull(inside.managed)
        assertEquals("retry", inside.pkg)
        assertEquals("no Telecom call inside the back-off", listOf(0L, 1_000L), calls)
        assertEquals(true, after.managed)
        assertEquals("shell", after.pkg)
        assertEquals("the witness line counts the transport failure", 1, after.transports)
    }

    @Test
    fun `T46b both names refused caches none, and the next 100 samples make no Telecom call`() {
        val w = witness({ ManagedAnswer.Refused })

        val first = w.read(needForeign = false)
        val before = calls.size
        repeat(100) { now += 333L; w.read(needForeign = false) }

        assertEquals("none", first.pkg)
        assertEquals(2, before)
        assertEquals(2, calls.size)
    }

    @Test
    fun `T46c Telecom failing for ten minutes is asked at most 152 times, and still asked at the end`() {
        val w = witness({ ManagedAnswer.Transport("RemoteException") })
        var lastPkg = ""

        while (now <= 600_000L) { lastPkg = w.read(needForeign = false).pkg; now += 100L }

        assertTrue("calls ${calls.size}", calls.size in 140..152)
        assertTrue("still tried in the last ten seconds", calls.last() >= 590_000L)
        assertEquals("retry", lastPkg)
    }

    @Test
    fun `T46d an unknown app uid is looked up again after its own back-off, and the probe then reads`() {
        var lookups = 0
        val w = witness({ ManagedAnswer.Value(true) }, appUid = { lookups++; if (lookups == 1) null else 10_123 })

        val first = w.read(needForeign = true)
        now = 400L
        val inside = w.read(needForeign = true)
        now = 1_000L
        val after = w.read(needForeign = true)

        assertNull("unknown uid: the probe fails closed", first.foreignCallRecorder)
        assertNull(inside.foreignCallRecorder)
        assertEquals("one lookup, then none inside its back-off", 2, lookups)
        assertEquals(false, after.foreignCallRecorder)
        assertTrue(after.appUidKnown)
    }

    @Test
    fun `T46e an app uid unknown for two minutes never holds a Telecom read back`() {
        val w = witness({ ManagedAnswer.Value(true) }, appUid = { null })
        val reads = ArrayList<String>()

        while (now <= 120_000L) { val r = w.read(needForeign = true); reads += "${r.managed}/${r.pkg}"; now += 333L }

        assertTrue(reads.toString(), reads.all { it == "true/shell" })
        assertEquals("every sample asked Telecom", reads.size, calls.size)
    }
}
