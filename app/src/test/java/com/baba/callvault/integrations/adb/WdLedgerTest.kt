/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.templates.WdLines
import com.baba.callvault.utils.safelog.SafeLine
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-A (BabApps #434): the ledger keeps who changed the switch last apart from what the user wants, and survives a process death. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WdLedgerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: SharedPreferences
    private var now = 100_000L
    private var boot = 7

    @Before
    fun setUp() {
        prefs = context.getSharedPreferences("test_wd_ledger", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    private fun ledger() = WdLedger(prefs, { now }, { boot })

    @Test
    fun `a fresh ledger knows nothing and the user wants nothing`() {
        val l = ledger()
        assertEquals(UserWdWish.NONE, l.wish)
        assertNull(l.lastChange)
        assertNull(l.onOwner)
        assertFalse(l.weOwnCurrentOn)
    }

    @Test
    fun `the wish and the last change survive a process restart`() {
        ledger().apply {
            recordChange(1, WdActor.OURS, "our own write")
            setWish(UserWdWish.WANTS_ON, "user asked")
        }
        val after = ledger() // a new instance on the same prefs: the process died
        assertEquals(UserWdWish.WANTS_ON, after.wish)
        assertEquals(WdChange(1, WdActor.OURS, 100_000L, 7, "our own write"), after.lastChange)
        assertEquals(WdActor.OURS, after.onOwner)
        assertTrue(after.weOwnCurrentOn)
    }

    @Test
    fun `a change by a third party or Android never moves the wish`() {
        val l = ledger().apply { setWish(UserWdWish.WANTS_OFF, "user tapped") }
        l.recordChange(1, WdActor.THIRD_PARTY, "tls connect not ours")
        assertEquals(UserWdWish.WANTS_OFF, l.wish)
        assertEquals(WdActor.THIRD_PARTY, l.onOwner)
        assertFalse(l.weOwnCurrentOn)
        l.recordChange(0, WdActor.ANDROID, "wifi lost")
        assertEquals(UserWdWish.WANTS_OFF, l.wish)
        assertNull("an off has no owner", l.onOwner)
    }

    @Test
    fun `an on by someone else takes the ownership from us`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        l.recordChange(0, WdActor.ANDROID, "refused")
        l.recordChange(1, WdActor.UNKNOWN, "no evidence")
        assertEquals(WdActor.UNKNOWN, l.onOwner)
        assertFalse(l.weOwnCurrentOn)
    }

    @Test
    fun `unmarking one value keeps the other value's mark`() {
        val l = ledger()
        l.markOwn(0)
        l.markOwnPending(1)
        l.unmarkOwn(1)
        assertTrue("the off mark survives", l.isOwnRecent(0))
        assertFalse("the on mark is gone", l.isOwnRecent(1))
    }

    @Test
    fun `a pending mark counts, a confirmed on supersedes the off after its grace`() {
        val l = ledger()
        l.markOwn(0)
        l.markOwnPending(1)
        assertTrue(l.isOwnRecent(1))
        l.confirmOwn(1)
        assertTrue("the off still explains a late event inside the grace", l.isOwnRecent(0))
        now += OwnWriteMarks.SUPERSEDED_GRACE_MS + 1
        assertFalse("after the grace only the newest write counts", l.isOwnRecent(0))
        assertTrue(l.isOwnRecent(1))
    }

    @Test
    fun `own write marks survive a process restart in the same boot`() {
        ledger().markOwn(1)
        now += 2_000
        assertTrue(ledger().isOwnRecent(1))
        now += OwnWriteMarks.WINDOW_MS
        assertFalse("and still expire", ledger().isOwnRecent(1))
    }

    @Test
    fun `a new boot invalidates the marks`() {
        ledger().markOwn(1)
        boot = 8
        assertFalse(ledger().isOwnRecent(1))
    }

    @Test
    fun `resetForNewBoot clears every mark and nothing else`() {
        val l = ledger().apply { markOwn(0); markOwn(1); setWish(UserWdWish.WANTS_OFF, "x") }
        l.resetForNewBoot()
        assertFalse(l.isOwnRecent(0))
        assertFalse(l.isOwnRecent(1))
        assertEquals(UserWdWish.WANTS_OFF, l.wish)
    }

    @Test
    fun `migration turns an old user-off flag into a question never into a wish to stay off`() {
        val l = ledger().apply { migrate(oldTurnedOffByUser = true, oldEnabledByUs = false, wdReadsOn = false) }
        assertEquals(UserWdWish.ASKING, l.wish)
        assertNull(l.onOwner)
    }

    @Test
    fun `migration keeps ownership of an on we switched on only while it still reads on`() {
        val still = ledger().apply { migrate(oldTurnedOffByUser = false, oldEnabledByUs = true, wdReadsOn = true) }
        assertEquals(WdActor.OURS, still.onOwner)
        prefs.edit().clear().commit()
        val gone = ledger().apply { migrate(oldTurnedOffByUser = false, oldEnabledByUs = true, wdReadsOn = false) }
        assertEquals("not provable in this boot: never released", WdActor.UNKNOWN, gone.onOwner)
        assertFalse(gone.weOwnCurrentOn)
    }

    @Test
    fun `migration runs once`() {
        ledger().apply { migrate(true, false, false); setWish(UserWdWish.WANTS_ON, "user answered") }
        ledger().migrate(oldTurnedOffByUser = true, oldEnabledByUs = false, wdReadsOn = false)
        assertEquals(UserWdWish.WANTS_ON, ledger().wish)
    }

    @Test
    fun `an on we own is not ours any more when the value changed while another tool had the switch`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        l.markLeftBuiltIn()
        assertTrue(l.reconcileAtWatchStart(readNow = 0))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
    }

    @Test
    fun `an on we own is not ours any more when it cannot be read after Shizuku mode`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours"); markLeftBuiltIn() }
        assertTrue(l.reconcileAtWatchStart(readNow = null))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
    }

    @Test
    fun `an on we own stays ours when it reads the same after Shizuku mode`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours"); markLeftBuiltIn() }
        assertFalse(l.reconcileAtWatchStart(readNow = 1))
        assertEquals(WdActor.OURS, l.onOwner)
    }

    @Test
    fun `every start of the watch reconciles, a differing read drops ownership even with no stay in another mode`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        assertTrue(l.reconcileAtWatchStart(readNow = 0))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
        assertEquals("the read is recorded as an unknown actor's change", WdActor.UNKNOWN, l.lastChange?.by)
        assertEquals(0, l.lastChange?.value)
    }

    @Test
    fun `an unchanged read at the watch start keeps what we own`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        assertFalse(l.reconcileAtWatchStart(readNow = 1))
        assertEquals(WdActor.OURS, l.onOwner)
    }

    @Test
    fun `an unreadable value at the watch start drops ownership and leaves the value unknown`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        assertTrue(l.reconcileAtWatchStart(readNow = null))
        assertNull(l.lastKnownValueThisBoot())
    }

    @Test
    fun `a change seen while another mode held the switch drops ownership although the end value is the same`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours"); markLeftBuiltIn() }
        l.noteChangedWhileAway() // off and on again in Shizuku mode
        assertTrue(l.reconcileAtWatchStart(readNow = 1))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
    }

    @Test
    fun `a change noted while built-in mode is active is not an away change`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        l.noteChangedWhileAway()
        assertFalse(l.reconcileAtWatchStart(readNow = 1))
    }

    @Test
    fun `a recorded change does not end the stay in another mode`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours"); markLeftBuiltIn() }
        l.recordChange(1, WdActor.OURS, "an own write while away")
        assertTrue(l.isAway)
        assertNull("not vouched for while another mode held it", l.lastKnownValueThisBoot())
    }

    @Test
    fun `an unreadable change or a watch gap leaves the value unknown and unowned, a known value ends it`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        assertEquals(1, l.lastKnownValueThisBoot())
        l.markValueUnknown()
        assertNull(l.lastKnownValueThisBoot())
        assertEquals(WdActor.UNKNOWN, l.onOwner)
        l.recordChange(1, WdActor.UNKNOWN, "seen again")
        assertEquals(1, l.lastKnownValueThisBoot())
    }

    @Test
    fun `value unknown survives a restart`() {
        ledger().apply { recordChange(1, WdActor.OURS, "ours"); markValueUnknown() }
        assertNull(ledger().lastKnownValueThisBoot())
    }

    @Test
    fun `the old user-off flag is a question only while the switch is off or unreadable`() {
        assertEquals(UserWdWish.NONE, ledger().apply { migrate(true, false, wdReadsOn = true) }.wish)
        prefs.edit().clear().commit()
        assertEquals(UserWdWish.ASKING, ledger().apply { migrate(true, false, wdReadsOn = false) }.wish)
        prefs.edit().clear().commit()
        assertEquals(UserWdWish.ASKING, ledger().apply { migrate(true, false, wdReadsOn = null) }.wish)
    }

    @Test
    fun `an unreadable switch at migration gives no ownership`() {
        assertEquals(WdActor.UNKNOWN, ledger().apply { migrate(false, true, wdReadsOn = null) }.onOwner)
    }

    @Test
    fun `the question ends back to what the wish was, and never to wanting it on`() {
        val l = ledger().apply { setWish(UserWdWish.WANTS_ON, "x"); setWish(UserWdWish.ASKING, "unknown off") }
        assertEquals(UserWdWish.WANTS_ON, l.wishBeforeAsking)
        assertTrue(l.endAskingBackToBefore("on again"))
        assertEquals(UserWdWish.NONE, l.wish)
        assertFalse("nothing to end", l.endAskingBackToBefore("again"))
    }

    @Test
    fun `the question ends back to wanting it off when that is what it was`() {
        val l = ledger().apply { setWish(UserWdWish.WANTS_OFF, "x"); setWish(UserWdWish.ASKING, "unknown off") }
        l.endAskingBackToBefore("on again")
        assertEquals(UserWdWish.WANTS_OFF, l.wish)
    }

    @Test
    fun `the compare-and-set operations move only from the value they expect`() {
        val l = ledger().apply { setWish(UserWdWish.WANTS_OFF, "x"); setOnOwner(WdActor.OURS) }
        assertFalse(l.setWishIf(UserWdWish.NONE, UserWdWish.WANTS_ON, "no"))
        assertEquals(UserWdWish.WANTS_OFF, l.wish)
        assertTrue(l.setWishIf(UserWdWish.WANTS_OFF, UserWdWish.NONE, "yes"))
        assertFalse(l.setOnOwnerIf(WdActor.USER, null))
        assertTrue(l.setOnOwnerIf(WdActor.OURS, WdActor.UNKNOWN))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
    }

    @Test
    fun `every recorded change ends a held look back, and a newer change is told apart`() {
        val l = ledger().apply { recordChange(0, WdActor.UNKNOWN, "off") }
        val at = now
        l.holdForRetroEvidence(at)
        assertEquals(at, l.retroEvidenceAt())
        assertFalse(l.hasChangeNewerThan(at))
        now += 5
        l.recordChange(1, WdActor.USER, "on")
        assertNull(l.retroEvidenceAt())
        assertTrue(l.hasChangeNewerThan(at))
    }

    @Test
    fun `the question is rate limited by the wall clock`() {
        var wall = 1_000_000L
        val l = WdLedger(prefs, { now }, { boot }, wallClock = { wall })
        assertFalse(l.askedWithin(60_000))
        l.markAsked()
        wall += 30_000
        assertTrue(l.askedWithin(60_000))
        wall += 60_000
        assertFalse(l.askedWithin(60_000))
    }

    @Test
    fun `a wish move and a failed write are said in the log`() {
        val lines = mutableListOf<String>()
        val l = WdLedger(prefs, { now }, { boot }, log = { lines += it.render() })
        l.setWish(UserWdWish.WANTS_OFF, SafeLine.of(WdLines.WHY_USER_OFF))
        assertEquals(listOf("Wireless debugging: what the user wants moves from NONE to WANTS_OFF (user off)"), lines)
    }

    @Test
    fun `a reason given as text is looked up in the closed table, and anything else reads other`() {
        val lines = mutableListOf<String>()
        val l = WdLedger(prefs, { now }, { boot }, log = { lines += it.render() })
        l.setWish(UserWdWish.WANTS_OFF, "the user answered: it was them")
        l.setWish(UserWdWish.ASKING, "the user tapped Dana Cohen")
        assertEquals(
            listOf(
                "Wireless debugging: what the user wants moves from NONE to WANTS_OFF (the user answered: it was them)",
                "Wireless debugging: what the user wants moves from WANTS_OFF to ASKING (<other>)",
            ),
            lines,
        )
    }

    @Test
    fun `the last known value is only offered for the boot it was seen in`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        assertEquals(1, l.lastKnownValueThisBoot())
        boot = 8
        assertNull(ledger().lastKnownValueThisBoot())
    }

    @Test
    fun `a migrated owner with no recorded change is dropped when the first truthful read is off`() {
        val l = ledger().apply { migrate(false, true, wdReadsOn = true) }
        assertEquals(WdActor.OURS, l.onOwner)
        assertTrue(l.reconcileAtWatchStart(readNow = 0))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
    }

    @Test
    fun `a migrated owner with no recorded change stays while the switch reads on`() {
        val l = ledger().apply { migrate(false, true, wdReadsOn = true) }
        assertFalse(l.reconcileAtWatchStart(readNow = 1))
        assertEquals(WdActor.OURS, l.onOwner)
    }

    @Test
    fun `the look back is one atomic step that applies only while the question stands and nothing newer was recorded`() {
        val l = ledger().apply { recordChange(0, WdActor.UNKNOWN, "off"); setWish(UserWdWish.ASKING, "unknown") }
        val at = now
        now += 5
        assertTrue(l.settleLookBack(at, WdActor.ANDROID, "looked back"))
        assertEquals(UserWdWish.NONE, l.wish)
        assertEquals(WdActor.ANDROID, l.lastChange?.by)
    }

    @Test
    fun `the look back leaves an answer given meanwhile and a newer change alone, changing nothing`() {
        val answered = ledger().apply { recordChange(0, WdActor.UNKNOWN, "off"); setWish(UserWdWish.ASKING, "unknown"); setWish(UserWdWish.WANTS_OFF, "answered") }
        assertFalse(answered.settleLookBack(now, WdActor.ANDROID, "looked back"))
        assertEquals(UserWdWish.WANTS_OFF, answered.wish)
        prefs.edit().clear().commit()
        val l = ledger().apply { recordChange(0, WdActor.UNKNOWN, "off"); setWish(UserWdWish.ASKING, "unknown") }
        val at = now
        now += 5
        l.recordChange(1, WdActor.USER, "a newer on")
        assertFalse(l.settleLookBack(at, WdActor.ANDROID, "looked back"))
        assertEquals(UserWdWish.ASKING, l.wish)
        assertEquals(1, l.lastChange?.value)
    }

    @Test
    fun `a post failure is said once per question and again for a new one`() {
        val l = ledger().apply { setWish(UserWdWish.ASKING, "unknown") }
        assertTrue(l.markPostFailureSaid())
        assertFalse(l.markPostFailureSaid())
        l.resetAsked()
        assertTrue(l.markPostFailureSaid())
    }

    @Test
    fun `the last change is offered only while the ledger vouches for it`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "on") }
        assertEquals(1, l.lastChangeIfKnown()?.value)
        l.markValueUnknown()
        assertNull(l.lastChangeIfKnown())
    }
}
