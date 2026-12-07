/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.R
import com.baba.callvault.server.OtherCaptures.Reading
import com.baba.callvault.server.VoipCallCandidates.RawCap
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 round 3: the give-up names its real cause, the user's text follows the cause, and a pending forced re-take never turns off the normal path. */
class A11yRound3CauseTest {
    private class Fake : A11yUidAccess {
        var list = mutableListOf<Int>(); var dumpOk = true
        override fun readDump(): String? = if (!dumpOk) null else if (list.isEmpty()) "\tAccessibility UIDs: No UIDs present." else
            "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        override fun write(uids: List<Int>): Int { list = uids.toMutableList(); return 0 }
    }

    private val fake = Fake()
    private var reopenWorks = true
    private val gaveUp = ArrayList<Int>()
    private val kit = NearGuardKit(
        A11yHold(fake, { 0L }), { listOf(RawCap(10500, 1, true, true)) }, { 10500 }, { false }, {}, { reopenWorks }, { gaveUp += it },
    )

    @Test fun `a re-assert that fails is said as such, the path stays A11Y and the cause is not QUIRK`() {
        kit.hold.begin()
        fake.dumpOk = false
        assertTrue(kit.near.tick(1_000) { null })
        assertEquals(A11yWord.REASSERT_FAILED, kit.giveUpCause)
        assertEquals(A11yWord.A11Y, kit.hold.path.path)
        assertEquals(listOf(10500), gaveUp)
    }

    @Test fun `a re-open that fails is said as such and is not a quirk either`() {
        kit.hold.begin()
        reopenWorks = false
        assertTrue(kit.near.tick(1_000) { null })
        assertEquals(A11yWord.REOPEN_FAILED, kit.giveUpCause)
        assertEquals(A11yWord.A11Y, kit.hold.path.path)
    }

    @Test fun `the list confirmed ON and the call app silenced again after the re-open is the quirk`() {
        kit.hold.begin()
        assertTrue(kit.near.tick(1_000) { null })
        assertTrue(kit.near.tick(2_500) { null })
        assertEquals(A11yWord.QUIRK, kit.giveUpCause)
        assertEquals(MicPath.QUIRK, kit.hold.path)
    }

    @Test fun `only a real quirk gets the sharing text, every other cause keeps the existing one`() {
        fun notice(cause: A11yWord) = MicYield.noticeFor(GuardEvidence.line(cause, 1_000L, 2))
        assertEquals(R.string.voip_mic_sharing_ignored_warning, notice(A11yWord.QUIRK))
        for (c in listOf(A11yWord.NO_LIST, A11yWord.REASSERT_FAILED, A11yWord.REOPEN_FAILED, A11yWord.GUARD_GAVE_UP)) {
            assertEquals(c.name, R.string.voip_mic_yielded_warning, notice(c))
        }
    }

    // ---- 6: a pending forced re-take never turns off the normal path ----

    private class Rec(private val live: AtomicInteger) { init { live.incrementAndGet() }; fun release() { live.decrementAndGet() } }
    private class A11yFake(var on: Boolean) : A11yNear {
        override val retakesStopped = false
        override fun confirmOn(why: A11yWord) = on
    }

    private val live = AtomicInteger(0)
    private var opened = 0
    private var realReads = 0
    private val a11y = A11yFake(on = false)
    private val slot = RecordSlot<Rec> { it.release() }
    private val modeWatch = CallModeWatch({ 3 }, pollMs = 20)
    private val near = NearCapture(
        slot, QuietMicStreak(15), MicMuteWatch({ false }, pollMs = 20), modeWatch, { true }, { it.release() }, { }, { },
        otherCaptures = { realReads++; Reading.None }, a11y = a11y, cachedOthers = { Reading.None },
    )

    private fun chunk(rec: Rec, atMs: Long) = near.onChunk(rec, true, false, atMs, { true }, { opened++; Rec(live) }, { }, { null }, forceRetake = true)

    @Test fun `a pending forced re-take with the list off still lets a full streak re-take, and reads nothing on the feeder meanwhile`() {
        val rec = Rec(live).also { slot.install(it) { true }; modeWatch.sample(0) }
        val results = (0 until 14).map { chunk(rec, 100 + it * 20L) }
        assertTrue(results.all { it.kind == NearCapture.Kind.IDLE })
        assertEquals("the other-captures read ran on the feeder before a streak was full", 0, realReads)
        assertEquals(1, (14 until 16).map { chunk(rec, 100 + it * 20L) }.count { it.kind == NearCapture.Kind.RETOOK })
        assertEquals(1, opened)
    }

    @Test fun `a forced re-take with the list on fires at once from the cached reading`() {
        a11y.on = true
        val rec = Rec(live).also { slot.install(it) { true }; modeWatch.sample(0) }
        assertEquals(NearCapture.Kind.RETOOK, chunk(rec, 100).kind)
        assertFalse(opened == 0)
    }
}
