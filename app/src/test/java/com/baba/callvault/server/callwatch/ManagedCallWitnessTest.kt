/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #569 r4, design §1.5 (T35): the managed-call witness's calling package, and the probes' uid filter. */
class ManagedCallWitnessTest {
    private class Telecom(val answers: Map<String, Any?>) {
        val calls = ArrayList<String>()
        fun call(pkg: String): Boolean? {
            calls += pkg
            val a = answers[pkg]
            if (a is Throwable) throw a
            return a as Boolean?
        }
    }

    private fun witness(uid: Int, telecom: Telecom, cache: ManagedCallWitness.PkgCache = ManagedCallWitness.PkgCache()) =
        ManagedCallWitness(uid = uid, managedCall = telecom::call, recorders = { emptyList() }, players = { emptyList() }, appUid = null, cache = cache)

    @Test
    fun `a shell host tries com android shell first, a root host tries root first`() {
        val shell = Telecom(mapOf("com.android.shell" to true))
        witness(2000, shell).managed()
        assertEquals(listOf("com.android.shell"), shell.calls)

        val root = Telecom(mapOf("root" to true))
        val r = witness(0, root).managed()
        assertEquals(listOf("root"), root.calls)
        assertEquals("root", r.pkg)
    }

    @Test
    fun `a SecurityException or a null answer tries the other name once`() {
        val t = Telecom(mapOf("com.android.shell" to SecurityException("no"), "root" to false))
        val r = witness(0, Telecom(mapOf("root" to SecurityException("no"), "com.android.shell" to true))).managed()
        assertEquals(true, r.value)
        assertEquals("shell", r.pkg)
        val r2 = witness(2000, t).managed()
        assertEquals(false, r2.value)
        assertEquals(listOf("com.android.shell", "root"), t.calls)
        assertEquals("root", r2.pkg)

        val nullFirst = Telecom(mapOf("root" to null, "com.android.shell" to true))
        assertEquals(true, witness(0, nullFirst).managed().value)
        assertEquals(listOf("root", "com.android.shell"), nullFirst.calls)
    }

    @Test
    fun `the winner is cached, so the next read makes one call`() {
        val t = Telecom(mapOf("root" to SecurityException("no"), "com.android.shell" to true))
        val cache = ManagedCallWitness.PkgCache()
        val w = witness(0, t, cache)
        w.managed()
        t.calls.clear()
        val again = w.managed()
        assertEquals(listOf("com.android.shell"), t.calls)
        assertEquals(true, again.value)
        // A second witness sharing the process cache also calls once.
        t.calls.clear()
        witness(0, t, cache).managed()
        assertEquals(1, t.calls.size)
    }

    @Test
    fun `a cached name that later answers null is a transient null, the other name is not tried again`() {
        val answers = mutableMapOf<String, Any?>("com.android.shell" to true)
        val t = Telecom(answers)
        val w = witness(2000, t)
        w.managed()
        answers["com.android.shell"] = null
        t.calls.clear()
        assertNull(w.managed().value)
        assertEquals(listOf("com.android.shell"), t.calls)
    }

    @Test
    fun `when neither name answers the witness reads null with pkg none and never retries`() {
        val t = Telecom(mapOf("root" to SecurityException("no"), "com.android.shell" to SecurityException("no")))
        val w = witness(0, t)
        val r = w.managed()
        assertNull(r.value)
        assertEquals("none", r.pkg)
        assertEquals(2, t.calls.size)
        w.managed(); w.managed()
        assertEquals("no more retries in this process", 2, t.calls.size)
    }

    @Test
    fun `the foreign recorder probe counts VOICE_COMMUNICATION and MIC recorders of another app only`() {
        fun probe(facts: List<ManagedCallWitness.AudioFact>?, appUid: Int? = 10_999) =
            ManagedCallWitness(uid = 2000, managedCall = { true }, recorders = { facts }, players = { emptyList() }, appUid = appUid, ownUid = 2000)
                .read(needForeign = true).foreignCallRecorder
        val vc = ManagedCallWitness.SOURCE_VOICE_COMMUNICATION
        val mic = ManagedCallWitness.SOURCE_MIC
        assertEquals(true, probe(listOf(ManagedCallWitness.AudioFact(10_123, vc))))
        assertEquals(true, probe(listOf(ManagedCallWitness.AudioFact(10_123, mic))))
        assertEquals("a system uid (telephony, IMS) is not a call app", false, probe(listOf(ManagedCallWitness.AudioFact(1_001, vc))))
        assertEquals("our own", false, probe(listOf(ManagedCallWitness.AudioFact(2000, vc))))
        assertEquals("the app's own", false, probe(listOf(ManagedCallWitness.AudioFact(10_200, mic)), appUid = 10_200))
        assertEquals("another source", false, probe(listOf(ManagedCallWitness.AudioFact(10_123, 6))))
        assertNull("a hidden uid is unknown", probe(listOf(ManagedCallWitness.AudioFact(-1, vc))))
        assertNull("an unreadable list is unknown", probe(null))
        assertEquals(false, probe(emptyList()))
    }

    @Test
    fun `the player probe counts active VOICE_COMMUNICATION players of another app, never a system uid`() {
        fun probe(facts: List<ManagedCallWitness.AudioFact>?) =
            ManagedCallWitness(uid = 2000, managedCall = { true }, recorders = { emptyList() }, players = { facts }, appUid = 10_999, ownUid = 2000)
                .read(needForeign = true).voiceCommPlayer
        val vc = ManagedCallWitness.USAGE_VOICE_COMMUNICATION
        assertEquals(true, probe(listOf(ManagedCallWitness.AudioFact(10_050, vc))))
        assertEquals(false, probe(listOf(ManagedCallWitness.AudioFact(10_050, vc, active = false))))
        assertEquals(false, probe(listOf(ManagedCallWitness.AudioFact(1_001, vc))))
        assertEquals(false, probe(listOf(ManagedCallWitness.AudioFact(10_050, 1))))
        assertNull(probe(listOf(ManagedCallWitness.AudioFact(-1, vc))))
        assertNull(probe(null))
    }

    @Test
    fun `an unknown app uid fails the foreign probes closed and the witness line says so`() {
        val vc = ManagedCallWitness.SOURCE_VOICE_COMMUNICATION
        val w = ManagedCallWitness(uid = 2000, managedCall = { true }, recorders = { listOf(ManagedCallWitness.AudioFact(10_123, vc)) }, players = { emptyList() }, appUid = null, ownUid = 2000)
            .read(needForeign = true)
        assertNull("the app's own recorder could not be told from a foreign one", w.foreignCallRecorder)
        assertNull(w.voiceCommPlayer)
        assertFalse(w.appUidKnown)
        assertTrue("a known uid says nothing extra", ManagedCallWitness(uid = 2000, managedCall = { true }, recorders = { emptyList() }, players = { emptyList() }, appUid = 10_999, ownUid = 2000).read(true).appUidKnown)
    }

    @Test
    fun `the probes are read only when asked for`() {
        var recorderReads = 0
        val w = ManagedCallWitness(uid = 2000, managedCall = { true }, recorders = { recorderReads++; emptyList() }, players = { emptyList() }, appUid = 10_999)
        val without = w.read(needForeign = false)
        assertEquals(0, recorderReads)
        assertFalse(without.probed)
        assertNull(without.foreignCallRecorder)
        assertTrue(w.read(needForeign = true).probed)
        assertEquals(1, recorderReads)
    }
}
