/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.TrustAllowReply
import com.baba.callvault.server.TrustEntry
import com.baba.callvault.server.TrustSnapshot
import com.baba.callvault.utils.safelog.SafeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #554 design §4 (a) R0-R10, §7 TrustJoinRunnerTest: the runner's decisions through a fake of every port. */
class TrustJoinRunnerTest {

    private val home = TrustEntry("aa:bb:cc:00:00:01", "\"Home\"")
    private val homeSibling = TrustEntry("aa:bb:cc:00:00:02", "\"Home\"")
    private val work = TrustEntry("11:22:33:00:00:01", "\"Work\"")

    private class Fake : TrustJoinPorts {
        var facts = TrustGateFacts(standalone = true, settingOn = true, unlocked = true, inRevertWindow = false, callUp = false)
        var boot = 1
        var snapshots = ArrayDeque<TrustSnapshot?>()
        var lastSnapshot: TrustSnapshot? = null
        var identityAnswer: TrustSnapshot? = null
        var identityNull = false
        var guard: Pair<Boolean?, String?>? = true to null
        val allows = mutableListOf<List<TrustEntry>>()
        var allowVerifies = true
        var approveEnd = ApproveEnd.APPROVED
        val syncs = mutableListOf<Pair<TrustEntry, Boolean>>()
        var syncResult = SyncResult(SyncEnd.SYNCED_OFF, true)
        var toggles = 0
        var toggleEnd = TrustToggleEnd.TRUSTED
        var approves = 0
        var loopback = true
        var ab = false
        var third = false
        var quirk = false
        val trustedNoted = mutableListOf<TrustEntry>()
        val lines = mutableListOf<String>()
        var approvedBefore = false
        var memo: TrustBootMemo = TrustBootMemo.InMemory()
        var disableProven: Boolean? = true
        var runGate: java.util.concurrent.CountDownLatch? = null
        var runEntered: java.util.concurrent.CountDownLatch? = null

        override fun gate(): TrustGateFacts {
            runEntered?.countDown()
            runGate?.await(5, java.util.concurrent.TimeUnit.SECONDS)
            return facts
        }
        override fun bootCount() = boot
        override fun nowElapsed() = 1_000L
        override fun snapshot(): TrustSnapshot? = (if (snapshots.isEmpty()) lastSnapshot else snapshots.removeFirst()).also { lastSnapshot = it }
        override fun identity(): TrustSnapshot? = if (identityNull) null else identityAnswer ?: lastSnapshot
        override fun adbdGuard() = guard
        override fun allow(entries: List<TrustEntry>): TrustAllowReply? {
            allows += entries
            return TrustAllowReply(entries.map { allowVerifies }, null)
        }
        override fun approveAndSettle(current: TrustEntry): ApproveEnd { approves++; return approveEnd }
        override fun syncOff(current: TrustEntry, allowFirst: Boolean): SyncResult { syncs += current to allowFirst; return syncResult }
        override fun toggleWithTrust(current: TrustEntry): TrustToggleEnd { toggles++; return toggleEnd }
        override fun appLoopback() = loopback
        override fun autoBlocking() = ab
        override fun thirdPartyFresh() = third
        override fun quirkKeptOffWifi() = quirk
        override fun noteTrusted(entry: TrustEntry) { trustedNoted += entry }
        override fun noteRun(outcome: TrustOutcome) = Unit
        override fun log(line: SafeLine, warn: Boolean) { synchronized(lines) { lines += line.render() } }
        override fun approvedByUs(entry: TrustEntry) = approvedBefore
        override fun memo() = memo
        override fun waitDisableProven() = disableProven
    }

    private fun snap(
        current: TrustEntry? = home,
        trusted: Boolean? = false,
        served: Boolean? = false,
        wd: Int? = 0,
        reconnect: Boolean? = false,
        shape: Int? = 2,
        entries: Int? = 3,
        siblings: List<TrustEntry> = emptyList(),
        saved: List<TrustEntry> = emptyList(),
    ) = TrustSnapshot(current, trusted, served, wd, reconnect, shape, entries, siblings, saved, nearbyReadable = true)

    private fun runner(fake: Fake, vararg snaps: TrustSnapshot?): TrustJoinRunner {
        fake.snapshots = ArrayDeque(snaps.toList())
        return TrustJoinRunner(fake)
    }

    // ---- R0: the gate table ----

    @Test
    fun `R0 gate table - each refusal writes a TW_GATE line and touches nothing`() {
        val cases = listOf(
            TrustGateFacts(false, true, true, false, false) to "not-standalone",
            TrustGateFacts(true, false, true, false, false) to "setting-off",
            TrustGateFacts(true, true, false, false, false) to "locked-since-boot",
            TrustGateFacts(true, true, true, true, false) to "first-unlock",
            TrustGateFacts(true, true, true, false, true) to "call",
        )
        for ((facts, word) in cases) {
            val fake = Fake().apply { this.facts = facts }
            val out = runner(fake, snap(wd = 1)).run(TrustTrigger.JOIN)
            assertNull(word, out)
            assertTrue(word, fake.allows.isEmpty() && fake.toggles == 0 && fake.approves == 0 && fake.syncs.isEmpty())
            assertTrue(fake.lines.toString(), fake.lines.any { it == "TW_GATE $word" })
        }
    }

    @Test
    fun `R0 needs the recorder to answer the ping - no answer, nothing done`() {
        val fake = Fake()
        assertNull(runner(fake, null).run(TrustTrigger.JOIN))
        assertTrue(fake.lines.any { it == "TW_GATE recorder-ping" })
        assertTrue(fake.allows.isEmpty())
    }

    @Test
    fun `R0 does not need offline recording (MEDIUM-8) - a WD-reads-1 phone is trusted without it`() {
        val fake = Fake().apply { loopback = false } // offline recording off: no loopback listener
        val out = runner(fake, snap(wd = 1)).run(TrustTrigger.JOIN)
        assertEquals(TrustOutcome.TRUSTED_VERIFIED, out)
        assertEquals(listOf(listOf(home)), fake.allows)
    }

    @Test
    fun `R1 no identity is NO_WIFI_IDENTITY and nothing is allowed`() {
        val fake = Fake()
        assertEquals(TrustOutcome.NO_WIFI_IDENTITY, runner(fake, snap(current = null)).run(TrustTrigger.JOIN))
        assertTrue(fake.allows.isEmpty())
    }

    // ---- R2 / R3 ----

    @Test
    fun `R2 siblings are allowed on the 2-argument API when WD is not served`() {
        val fake = Fake()
        runner(fake, snap(trusted = true, siblings = listOf(homeSibling))).run(TrustTrigger.JOIN)
        assertEquals(listOf(listOf(homeSibling)), fake.allows)
    }

    @Test
    fun `R2 is skipped on the 3-argument API (a same-name allow would switch WD on there)`() {
        val fake = Fake()
        runner(fake, snap(trusted = true, shape = 3, siblings = listOf(homeSibling))).run(TrustTrigger.JOIN)
        assertTrue(fake.allows.isEmpty())
        assertTrue(fake.lines.any { it.startsWith("TW_ALLOW step=r2 skipped api-shape-3") })
    }

    @Test
    fun `R2 and R3 skipped while served or unknown keep the entries for the leave`() {
        val fake = Fake()
        val r = runner(fake, snap(trusted = true, served = true, siblings = listOf(homeSibling), saved = listOf(work)))
        r.run(TrustTrigger.JOIN)
        assertTrue(fake.allows.isEmpty())
        assertEquals(2, r.keptCount())
        val fake2 = Fake()
        val r2 = runner(fake2, snap(trusted = true, served = null, saved = listOf(work)))
        r2.run(TrustTrigger.JOIN)
        assertTrue(fake2.allows.isEmpty())
        assertEquals(1, r2.keptCount())
    }

    @Test
    fun `R3 saved networks nearby are allowed on every API when not served`() {
        val fake = Fake()
        runner(fake, snap(trusted = true, shape = 3, saved = listOf(work))).run(TrustTrigger.JOIN)
        assertEquals(listOf(listOf(work)), fake.allows)
    }

    @Test
    fun `R2 and R3 drop the current network read fresh right before the call (MEDIUM-7 roam)`() {
        val fake = Fake()
        // The phone roamed onto the sibling between the snapshot and the allow: the fresh read names it current.
        fake.identityAnswer = snap(current = homeSibling)
        runner(fake, snap(trusted = true, siblings = listOf(homeSibling))).run(TrustTrigger.JOIN)
        assertTrue(fake.allows.isEmpty())
        assertTrue(fake.lines.toString(), fake.lines.any { it.contains("dropped-current=1") })
    }

    @Test
    fun `R2 with no answer to the fresh identity read sends nothing and keeps the entries`() {
        val fake = Fake().apply { identityNull = true }
        val r = runner(fake, snap(trusted = true, siblings = listOf(homeSibling)))
        r.run(TrustTrigger.JOIN)
        assertTrue(fake.allows.isEmpty())
        assertEquals(1, r.keptCount())
    }

    @Test
    fun `at most 8 allows per run, one kept for the current network`() {
        val fake = Fake()
        val many = (10..25).map { TrustEntry("aa:bb:cc:00:00:$it", "\"Home\"") }
        runner(fake, snap(wd = 1, siblings = many), snap(wd = 1, siblings = many)).run(TrustTrigger.JOIN)
        assertEquals(TrustJoinRunner.MAX_ALLOWS_PER_RUN, fake.allows.sumOf { it.size })
        assertEquals(listOf(home), fake.allows.last())
    }

    @Test
    fun `at 200 entries no neighbours are added, said once per boot, the current network still is`() {
        val fake = Fake()
        val full = snap(wd = 1, entries = 200, siblings = listOf(homeSibling))
        val r = runner(fake, full, full, full, full)
        r.run(TrustTrigger.JOIN)
        r.run(TrustTrigger.JOIN)
        assertEquals(listOf(listOf(home), listOf(home)), fake.allows)
        assertEquals(1, fake.lines.count { it.startsWith("TW_LIST_FULL") })
    }

    // ---- R4 ----

    @Test
    fun `R4 trusted by the snapshot (BSSID, or SSID on 17) is ALREADY_TRUSTED and the current network is not allowed again`() {
        val fake = Fake()
        assertEquals(TrustOutcome.ALREADY_TRUSTED, runner(fake, snap(trusted = true, shape = 3, wd = 1)).run(TrustTrigger.JOIN))
        assertTrue(fake.allows.isEmpty())
        assertEquals(0, fake.approves)
    }

    // ---- R5 / R5r ----

    @Test
    fun `R5 WD reads 0, not reconnect - the built-in approve, then a clean read-back`() {
        val fake = Fake()
        val out = runner(fake, snap(wd = 0), snap(wd = 0, trusted = true, served = false)).run(TrustTrigger.JOIN)
        assertEquals(TrustOutcome.TRUSTED_VERIFIED, out)
        assertEquals(1, fake.approves)
        assertTrue(fake.syncs.isEmpty())
        assertEquals(listOf(home), fake.trustedNoted)
    }

    @Test
    fun `R5 read-back finds the server running with the switch at 0 - reconnect behaviour, goes to R5r without a second allow`() {
        val fake = Fake()
        runner(fake, snap(wd = 0), snap(wd = 0, trusted = true, served = true)).run(TrustTrigger.JOIN)
        assertEquals(listOf(home to false), fake.syncs)
    }

    @Test
    fun `R5 refused by the enable gate keeps the network for the leave`() {
        val fake = Fake().apply { approveEnd = ApproveEnd.ENABLE_GATE }
        val r = runner(fake, snap(wd = 0))
        assertEquals(TrustOutcome.ENABLE_GATE, r.run(TrustTrigger.JOIN))
        assertEquals(1, r.keptCount())
    }

    @Test
    fun `R5r - reconnect mode with WD at 0 approves then syncs, behind the guard`() {
        val fake = Fake()
        runner(fake, snap(wd = 0, reconnect = true)).run(TrustTrigger.JOIN)
        assertEquals(listOf(home to true), fake.syncs)
        assertEquals(0, fake.approves)
        val noUsb = Fake().apply { guard = false to "NOT_USB_DEBUGGING" }
        assertEquals(TrustOutcome.NOT_USB_DEBUGGING, runner(noUsb, snap(wd = 0, reconnect = true)).run(TrustTrigger.JOIN))
        assertTrue(noUsb.syncs.isEmpty())
    }

    @Test
    fun `R5r - the quirk counts as reconnect mode`() {
        val fake = Fake().apply { quirk = true }
        runner(fake, snap(wd = 0, reconnect = false)).run(TrustTrigger.JOIN)
        assertEquals(1, fake.syncs.size)
    }

    @Test
    fun `R5r HIDDEN_SERVER makes the rest of the boot use fix (a), and a new boot probes again`() {
        val fake = Fake().apply { syncResult = SyncResult(SyncEnd.HIDDEN_SERVER, true) }
        val s = snap(wd = 0, reconnect = true)
        val r = runner(fake, s, s, s)
        assertEquals(TrustOutcome.HIDDEN_SERVER, r.run(TrustTrigger.JOIN))
        assertEquals(TrustOutcome.DEFERRED_RECONNECT, r.run(TrustTrigger.JOIN))
        assertEquals(1, fake.syncs.size)
        assertEquals(1, r.keptCount())
        fake.boot = 2
        r.run(TrustTrigger.JOIN)
        assertEquals("probes are per boot (LOW-5)", 2, fake.syncs.size)
    }

    // ---- R6 / R7 / R8 ----

    @Test
    fun `R6 WD reads 1 - only behind the adbd guard (LOW-4), the BSSID kept for the leave`() {
        val fake = Fake().apply { guard = false to "NOT_USB_DEBUGGING" }
        val r = runner(fake, snap(wd = 1))
        assertEquals(TrustOutcome.NOT_USB_DEBUGGING, r.run(TrustTrigger.JOIN))
        assertTrue(fake.allows.isEmpty())
        assertEquals(1, r.keptCount())
        val unknown = Fake().apply { guard = null }
        assertEquals(TrustOutcome.GUARD_UNREADABLE, runner(unknown, snap(wd = 1)).run(TrustTrigger.JOIN))
        assertTrue(unknown.allows.isEmpty())
    }

    @Test
    fun `R6 approves directly first - verified ends it with no toggle`() {
        val fake = Fake()
        assertEquals(TrustOutcome.TRUSTED_VERIFIED, runner(fake, snap(wd = 1)).run(TrustTrigger.JOIN))
        assertEquals(0, fake.toggles)
        assertEquals(listOf(home), fake.trustedNoted)
    }

    @Test
    fun `R7 never toggles when served is false or unknown`() {
        for (served in listOf(false, null)) {
            val fake = Fake().apply { allowVerifies = false }
            val r = runner(fake, snap(wd = 1), snap(wd = 1, served = served))
            assertEquals(TrustOutcome.APPROVED_NOT_IN_LIST, r.run(TrustTrigger.JOIN))
            assertEquals(0, fake.toggles)
            assertEquals(1, r.keptCount())
        }
    }

    @Test
    fun `R8 toggles only when served, behind guard, loopback, Auto Blocker and third-party checks`() {
        fun attempt(setup: Fake.() -> Unit): Pair<TrustOutcome?, Int> {
            val fake = Fake().apply { allowVerifies = false }.apply(setup)
            val out = runner(fake, snap(wd = 1, served = true), snap(wd = 1, served = true)).run(TrustTrigger.JOIN)
            return out to fake.toggles
        }
        assertEquals(TrustOutcome.TRUSTED_VERIFIED to 1, attempt { })
        assertEquals(TrustOutcome.NOT_LOOPBACK to 0, attempt { loopback = false })
        assertEquals(TrustOutcome.AUTO_BLOCKER to 0, attempt { ab = true })
        assertEquals(TrustOutcome.THIRD_PARTY_WD to 0, attempt { third = true })
        assertEquals(TrustOutcome.DISABLE_NOT_PROVEN to 1, attempt { toggleEnd = TrustToggleEnd.DISABLE_NOT_PROVEN })
    }

    // ---- R10 ----

    @Test
    fun `R10 leave allows the kept entries once, then never again`() {
        val fake = Fake().apply { allowVerifies = false }
        val r = runner(fake, snap(wd = 1), snap(wd = 1, served = false))
        r.run(TrustTrigger.JOIN)
        fake.allows.clear()
        fake.identityAnswer = snap(current = null)
        assertEquals(1, r.leave())
        assertEquals(listOf(listOf(home)), fake.allows)
        assertEquals(0, r.leave())
        assertEquals(1, fake.allows.size)
    }

    @Test
    fun `R10 on a roam onto a kept sibling - no allow for it on 11-16 (MEDIUM-7)`() {
        val fake = Fake()
        val r = runner(fake, snap(trusted = true, served = true, siblings = listOf(homeSibling), saved = listOf(work)))
        r.run(TrustTrigger.JOIN)
        fake.identityAnswer = snap(current = homeSibling, shape = 2)
        r.leave()
        assertEquals(listOf(listOf(work)), fake.allows)
    }

    @Test
    fun `R10 on 17 drops every kept entry with the current name`() {
        val fake = Fake()
        val r = runner(fake, snap(trusted = true, shape = 3, served = true, saved = listOf(work)))
        r.run(TrustTrigger.JOIN)
        fake.allows.clear()
        fake.identityAnswer = snap(current = TrustEntry("11:22:33:00:00:99", "\"Work\""), shape = 3)
        r.leave()
        assertTrue(fake.allows.isEmpty())
    }

    @Test
    fun `a roam is a readable BSSID that differs from the one held - other callbacks fork nothing`() {
        val r = TrustJoinRunner(Fake())
        assertFalse("the first one is the join's, held only", r.isRoam("aa:bb:cc:00:00:01"))
        assertFalse(r.isRoam("aa:bb:cc:00:00:01"))
        assertFalse(r.isRoam(null))
        assertFalse(r.isRoam("02:00:00:00:00:00"))
        assertTrue(r.isRoam("AA:BB:CC:00:00:02"))
        r.forgetHeld()
        assertFalse(r.isRoam("aa:bb:cc:00:00:03"))
    }

    // ---- Round 2 (review rv-fix-554) ----

    @Test
    fun `H-1 - isRoam and forgetHeld never wait for a run in progress`() {
        val fake = Fake().apply {
            runGate = java.util.concurrent.CountDownLatch(1)
            runEntered = java.util.concurrent.CountDownLatch(1)
        }
        val r = runner(fake, snap(wd = 1))
        val t = Thread { r.run(TrustTrigger.JOIN) }.apply { isDaemon = true; start() }
        assertTrue(fake.runEntered!!.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val done = java.util.concurrent.CountDownLatch(1)
        Thread { r.isRoam("aa:bb:cc:00:00:09"); r.forgetHeld(); r.keptCount(); done.countDown() }.apply { isDaemon = true; start() }
        val returned = done.await(1, java.util.concurrent.TimeUnit.SECONDS)
        fake.runGate!!.countDown()
        t.join(5_000)
        assertTrue("a network callback waited on the run's monitor", returned)
    }

    @Test
    fun `H-4 - R6 runs with offline recording off - only the listener is missing`() {
        val fake = Fake().apply { guard = false to "NOT_LOOPBACK"; loopback = false }
        assertEquals(TrustOutcome.TRUSTED_VERIFIED, runner(fake, snap(wd = 1)).run(TrustTrigger.JOIN))
        assertEquals(listOf(listOf(home)), fake.allows)
    }

    @Test
    fun `H-4 - R5r runs without the listener too, R8 still needs it`() {
        val sync = Fake().apply { guard = false to "NOT_LOOPBACK"; loopback = false }
        runner(sync, snap(wd = 0, reconnect = true)).run(TrustTrigger.JOIN)
        assertEquals(1, sync.syncs.size)
        val toggle = Fake().apply { guard = false to "NOT_LOOPBACK"; allowVerifies = false }
        assertEquals(TrustOutcome.NOT_LOOPBACK, runner(toggle, snap(wd = 1, served = true), snap(wd = 1, served = true)).run(TrustTrigger.JOIN))
        assertEquals(0, toggle.toggles)
    }

    @Test
    fun `M-5 - an unverified network gets its actions twice per boot, then TRIED_THIS_BOOT, and again next boot`() {
        val fake = Fake().apply { allowVerifies = false; toggleEnd = TrustToggleEnd.DISABLE_NOT_PROVEN }
        val r = runner(fake, snap(wd = 1, served = true))
        repeat(2) { r.run(TrustTrigger.ROAM) }
        assertEquals(2, fake.toggles)
        assertEquals(TrustOutcome.TRIED_THIS_BOOT, r.run(TrustTrigger.ROAM))
        assertEquals(2, fake.toggles)
        assertEquals(1, r.keptCount())
        fake.boot = 2
        r.run(TrustTrigger.JOIN)
        assertEquals(3, fake.toggles)
    }

    @Test
    fun `M-5 - an unreadable keystore with our own earlier verify is ALREADY_TRUSTED, no toggle`() {
        val fake = Fake().apply { approvedBefore = true }
        assertEquals(TrustOutcome.ALREADY_TRUSTED, runner(fake, snap(wd = 1, served = true, trusted = null)).run(TrustTrigger.JOIN))
        assertTrue(fake.allows.isEmpty())
        assertEquals(0, fake.toggles)
    }

    @Test
    fun `L-2 - HIDDEN_SERVER survives a new runner (an OEM kill) in the same boot`() {
        val memo = TrustBootMemo.InMemory()
        val first = Fake().apply { this.memo = memo; syncResult = SyncResult(SyncEnd.HIDDEN_SERVER, false) }
        runner(first, snap(wd = 0, reconnect = true)).run(TrustTrigger.JOIN)
        val second = Fake().apply { this.memo = memo }
        runner(second, snap(wd = 0, reconnect = true)).run(TrustTrigger.JOIN)
        assertTrue("fix (a) in the same boot: no second sync", second.syncs.isEmpty())
    }

    @Test
    fun `M-4 - the leave waits for Android's DISABLE, keeps the entries once, then drops them`() {
        val fake = Fake().apply { allowVerifies = false }
        val r = runner(fake, snap(wd = 1), snap(wd = 1, served = false))
        r.run(TrustTrigger.JOIN)
        fake.allows.clear()
        fake.identityAnswer = snap(current = null)
        fake.disableProven = false
        assertEquals(0, r.leave())
        assertTrue(fake.lines.any { it.startsWith("TW_LEAVE_SKIPPED disable-not-proven") || it.contains("disable-not-proven") })
        assertEquals(1, r.keptCount())
        assertEquals(0, r.leave())
        assertEquals(0, r.keptCount())
        assertTrue(fake.allows.isEmpty())
    }

    @Test
    fun `sf M5 - a sync whose recorder did not answer is not SYNC_NOT_NEEDED`() {
        val fake = Fake().apply { syncResult = SyncResult(SyncEnd.NO_ANSWER, null) }
        assertEquals(TrustOutcome.SYNC_NOT_DONE, runner(fake, snap(wd = 0, reconnect = true)).run(TrustTrigger.JOIN))
    }

    @Test
    fun `TW_ALLOW says how many were unreadable and how many calls failed`() {
        val fake = Fake()
        runner(fake, snap(wd = 1)).run(TrustTrigger.JOIN)
        assertTrue(fake.lines.toString(), fake.lines.any { it.startsWith("TW_ALLOW step=r6 n=1 verified=1 unreadable=0 call-failed=0") })
    }

    @Test
    fun `M-7 - roam and connect at most once per 30 s, a bounce back to the access point just left is ignored`() {
        val t = TrustTriggerThrottle()
        assertTrue(t.allow(TrustTrigger.CONNECT, 0))
        assertFalse(t.allow(TrustTrigger.CONNECT, 10_000))
        assertTrue(t.allow(TrustTrigger.CONNECT, 31_000))
        assertTrue(t.allow(TrustTrigger.ROAM, 0, from = "a", to = "b"))
        assertFalse("bounce back to a", t.allow(TrustTrigger.ROAM, 40_000 - 35_000, from = "b", to = "a"))
        assertTrue(t.allow(TrustTrigger.JOIN, 1))
        assertTrue(t.allow(TrustTrigger.JOIN, 2))
        assertTrue(t.allow(TrustTrigger.ROAM, 60_000, from = "a", to = "c"))
    }
}
