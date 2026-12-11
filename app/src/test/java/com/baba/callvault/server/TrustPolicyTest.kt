/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §17.2's table, row by row, plus the record, the launch markers and the start-time parse (G13-C). */
class TrustPolicyTest {

    private val own = "0123456789abcdef0123456789abcdef"
    private val other = "fedcba9876543210fedcba9876543210"

    private fun facts(
        extra: String? = own, ownSecret: String? = own, stale: Boolean = false, nonce: Boolean = false,
        record: Boolean = false, heldElsewhere: Boolean = false,
    ) = DeliveryFacts(extra, ownSecret, stale, nonce, record, heldElsewhere)

    private fun judge(f: DeliveryFacts) = DeliveryJudge.judge(f)

    @Test fun `the equal secret is accepted`() = assertEquals(TrustVerdict.Accept(), judge(facts()))

    @Test fun `a different well-formed secret is refused as foreign`() =
        assertEquals(TrustVerdict.Refuse(DeliveryCause.FOREIGN_SECRET), judge(facts(extra = other)))

    @Test fun `a malformed secret is refused`() {
        assertEquals(TrustVerdict.Refuse(DeliveryCause.MALFORMED_SECRET), judge(facts(extra = "xyz")))
        assertEquals(TrustVerdict.Refuse(DeliveryCause.MALFORMED_SECRET), judge(facts(extra = own.uppercase())))
        assertEquals(TrustVerdict.Refuse(DeliveryCause.MALFORMED_SECRET), judge(facts(extra = own + "0")))
    }

    @Test fun `an absent secret is refused on the first run, with no record and no nonce` () =
        assertEquals(TrustVerdict.Refuse(DeliveryCause.NO_SECRET_NOT_OUR_LAUNCH), judge(facts(extra = null)))

    @Test fun `an absent secret from a redelivery of another apk is spared, never armed`() =
        assertEquals(TrustVerdict.Spare, judge(facts(extra = null, stale = true)))

    @Test fun `an absent secret is accepted by the fallback record`() =
        assertEquals(TrustVerdict.Accept(DeliveryCause.KEY_CHANNEL_FAILED), judge(facts(extra = null, record = true)))

    @Test fun `an absent secret is accepted for a successor whose nonce is valid`() =
        assertEquals(TrustVerdict.Accept(), judge(facts(extra = null, nonce = true)))

    @Test fun `a held live recorder is not displaced by another pid, with or without the secret`() {
        assertEquals(TrustVerdict.Refuse(DeliveryCause.NOT_HELD_PID), judge(facts(heldElsewhere = true)))
        assertEquals(TrustVerdict.Refuse(DeliveryCause.NOT_HELD_PID), judge(facts(extra = null, record = true, heldElsewhere = true)))
    }

    @Test fun `a successor with a valid nonce passes the held-pid rule`() =
        assertEquals(TrustVerdict.Accept(), judge(facts(heldElsewhere = true, nonce = true)))

    @Test fun `an unreadable own secret keeps today's uid rule`() {
        assertEquals(TrustVerdict.Accept(DeliveryCause.SECRET_UNREADABLE), judge(facts(ownSecret = null)))
        assertEquals(TrustVerdict.Accept(DeliveryCause.SECRET_UNREADABLE), judge(facts(extra = null, ownSecret = null)))
    }

    @Test fun `only the refusals are told`() {
        val told = DeliveryCause.values().filter { it.refusal }.toSet()
        assertEquals(setOf(DeliveryCause.FOREIGN_SECRET, DeliveryCause.MALFORMED_SECRET, DeliveryCause.NO_SECRET_NOT_OUR_LAUNCH, DeliveryCause.NOT_HELD_PID), told)
    }

    // ----- the fallback record -----

    private val rec = ChannelFailedRecord(pid = 4321, startTicks = 99_000L, bootCount = 7, writtenAtMs = 1_000_000L)

    @Test fun `the record matches only when pid, start time and boot all agree and it is fresh`() {
        assertTrue(rec.matches(4321, 99_000L, 7, 1_000_500L))
        assertFalse("another pid", rec.matches(4322, 99_000L, 7, 1_000_500L))
        assertFalse("pid reuse: another start time", rec.matches(4321, 99_001L, 7, 1_000_500L))
        assertFalse("no start time sent", rec.matches(4321, null, 7, 1_000_500L))
        assertFalse("another boot", rec.matches(4321, 99_000L, 8, 1_000_500L))
        assertFalse("unreadable boot", rec.matches(4321, 99_000L, -1, 1_000_500L))
        assertFalse("expired", rec.matches(4321, 99_000L, 7, 1_000_000L + ChannelFailedRecord.EXPIRES_MS + 1))
        assertFalse("a clock that went back", rec.matches(4321, 99_000L, 7, 999_000L))
    }

    @Test fun `the record round-trips and a damaged one is nothing`() {
        assertEquals(rec, ChannelFailedRecord.decode(rec.encode()))
        assertNull(ChannelFailedRecord.decode("1:2:3"))
        assertNull(ChannelFailedRecord.decode("a:b:c:d"))
        assertNull(ChannelFailedRecord.decode(null))
    }

    // ----- launch markers -----

    @Test fun `the launch markers are read and a line holding the secret is dropped`() {
        assertEquals(LaunchMarkers.Reading.Marker(LaunchMarkers.Pid(4321, 99_000L), false), LaunchMarkers.read("cv:pid:4321:99000", own))
        assertEquals(LaunchMarkers.Reading.Marker(null, true), LaunchMarkers.read("cv:nosecret", own))
        assertEquals(LaunchMarkers.Reading.HoldsSecret, LaunchMarkers.read("echo of $own here", own))
        assertEquals(LaunchMarkers.Reading.Other, LaunchMarkers.read("cv:pid:0:5", own))
        assertEquals(LaunchMarkers.Reading.Other, LaunchMarkers.read("cv:pid:12", own))
        assertEquals(LaunchMarkers.Reading.Other, LaunchMarkers.read("cv:pid:x:y", own))
    }

    @Test fun `the stream filter keeps markers and drops secret lines but passes the rest`() {
        val f = LaunchStreamFilter(own)
        val text = "RecorderServer starting pid=1 uid=2000 args=2\ncv:pid:4321:99000\nleak $own\ncv:nosecret\nlast line".toByteArray()
        val passed = String(f.feed(text, text.size)) + String(f.finish())
        assertEquals(LaunchMarkers.Pid(4321, 99_000L), f.pid)
        assertTrue(f.noSecret)
        assertEquals(1, f.dropped)
        assertTrue(passed.contains("RecorderServer starting"))
        assertTrue(passed.contains("last line"))
        assertFalse(passed.contains(own))
        assertFalse(passed.contains("cv:pid"))
    }

    // ----- start time -----

    @Test fun `the start time is field 22, found after the last bracket`() {
        val stat = "4321 (app (process)) S 1 4321 4321 0 -1 4194560 1 0 0 0 0 0 0 0 20 0 1 0 99000 1 2 3"
        assertEquals(99_000L, StartTicks.parse(stat))
        assertNull(StartTicks.parse("garbage"))
        assertNull(StartTicks.parse(null))
        assertNull(StartTicks.parse("1 (x) S 1 2"))
    }

    // ----- the launch command -----

    @Test fun `the secret is never in a launch command and the fallback does not read it`() {
        val apk = "/data/app/x/base.apk"
        val primary = LaunchWrapper.primary(apk)
        val fallback = LaunchWrapper.fallback(apk)
        assertFalse(primary.contains(own))
        assertTrue(primary.startsWith("read -r t c"))
        assertTrue(primary.contains("cv:nosecret"))
        assertTrue(primary.contains("cv:pid:"))
        assertTrue(primary.contains("unset t c"))
        assertFalse(fallback.contains("read -r"))
        assertTrue(fallback.contains("CV_IS_UNPROVEN=1"))
        assertTrue(fallback.contains("cv:pid:"))
        assertEquals("$own abc\n", LaunchWrapper.stdinLine(own, "abc"))
        assertEquals("$own -\n", LaunchWrapper.stdinLine(own, null))
    }

    @Test fun `a daemon with neither the key nor the fallback marker must exit, a fallback or a keyed one runs`() {
        assertTrue(DaemonTrust.read { null }.mustExit)
        assertFalse(DaemonTrust.read { if (it == "CV_IS") own else null }.mustExit)
        assertFalse(DaemonTrust.read { if (it == "CV_IS_UNPROVEN") "1" else null }.mustExit)
        assertTrue("a damaged key is no key", DaemonTrust.read { if (it == "CV_IS") "zz" else null }.mustExit)
        assertNull(DaemonTrust.read { if (it == "CV_CERT") "short" else null }.certHash)
    }

    @Test fun `a child process gets neither the key nor the certificate, a successor gets both`() {
        val b = ProcessBuilder("true")
        b.environment()["CV_IS"] = own; b.environment()["CV_CERT"] = "c"; b.environment()["CV_IS_UNPROVEN"] = "1"
        ChildEnv.of(b)
        assertNull(b.environment()["CV_IS"]); assertNull(b.environment()["CV_CERT"]); assertNull(b.environment()["CV_IS_UNPROVEN"])
        val s = ChildEnv.forSuccessor(ProcessBuilder("true"), DaemonTrust.Launch(own, "a".repeat(64), false))
        assertEquals(own, s.environment()["CV_IS"]); assertEquals("a".repeat(64), s.environment()["CV_CERT"])
        assertNull(s.environment()["CV_IS_UNPROVEN"])
        val f = ChildEnv.forSuccessor(ProcessBuilder("true"), DaemonTrust.Launch(null, null, true))
        assertEquals("1", f.environment()["CV_IS_UNPROVEN"]); assertNull(f.environment()["CV_IS"])
    }
}
