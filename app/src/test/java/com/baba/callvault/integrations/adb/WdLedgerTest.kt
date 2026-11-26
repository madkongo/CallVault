/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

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
        assertTrue(l.onBuiltInWatchStart(readNow = 0))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
    }

    @Test
    fun `an on we own is not ours any more when it cannot be read after Shizuku mode`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours"); markLeftBuiltIn() }
        assertTrue(l.onBuiltInWatchStart(readNow = null))
        assertEquals(WdActor.UNKNOWN, l.onOwner)
    }

    @Test
    fun `an on we own stays ours when it reads the same after Shizuku mode`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours"); markLeftBuiltIn() }
        assertFalse(l.onBuiltInWatchStart(readNow = 1))
        assertEquals(WdActor.OURS, l.onOwner)
    }

    @Test
    fun `the Shizuku stamp is used once and no stamp changes nothing`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        assertFalse(l.onBuiltInWatchStart(readNow = 0))
        assertEquals(WdActor.OURS, l.onOwner)
    }

    @Test
    fun `the last known value is only offered for the boot it was seen in`() {
        val l = ledger().apply { recordChange(1, WdActor.OURS, "ours") }
        assertEquals(1, l.lastKnownValueThisBoot())
        boot = 8
        assertNull(ledger().lastKnownValueThisBoot())
    }
}
