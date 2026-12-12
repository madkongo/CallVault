/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #463: the OnePlus revert at the first unlock, its attribution, and the rules for putting Wireless debugging back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnlockReapplyPolicyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val originalCheck = FirstUnlock.unlockedCheck

    @After fun tearDown() {
        FirstUnlock.unlockedCheck = originalCheck
        FirstUnlock.forgetForTest()
    }

    private val ok = UnlockReapplyPolicy.Inputs(
        usesAdb = true, wish = UserWdWish.NONE, refusalStands = false, autoBlocked = false, callInProgress = false,
        wifi = WifiState.CONNECTED, wdNow = WdState.OFF, lastIsTheRevert = true,
    )

    @Test fun `nothing standing against it lets the re-apply run`() {
        assertNull(UnlockReapplyPolicy.blockOf(ok))
        assertNull("the user wanting it on is no block", UnlockReapplyPolicy.blockOf(ok.copy(wish = UserWdWish.WANTS_ON)))
    }

    @Test fun `each guard blocks on its own`() {
        assertEquals(UnlockReapplyPolicy.Block.NOT_BUILT_IN, UnlockReapplyPolicy.blockOf(ok.copy(usesAdb = false)))
        assertEquals(UnlockReapplyPolicy.Block.WISH_OFF, UnlockReapplyPolicy.blockOf(ok.copy(wish = UserWdWish.WANTS_OFF)))
        assertEquals(UnlockReapplyPolicy.Block.ASKING, UnlockReapplyPolicy.blockOf(ok.copy(wish = UserWdWish.ASKING)))
        assertEquals(UnlockReapplyPolicy.Block.REFUSAL, UnlockReapplyPolicy.blockOf(ok.copy(refusalStands = true)))
        assertEquals(UnlockReapplyPolicy.Block.AUTO_BLOCKER, UnlockReapplyPolicy.blockOf(ok.copy(autoBlocked = true)))
        assertEquals(UnlockReapplyPolicy.Block.CALL, UnlockReapplyPolicy.blockOf(ok.copy(callInProgress = true)))
        assertEquals("an unreadable call state is a call", UnlockReapplyPolicy.Block.CALL, UnlockReapplyPolicy.blockOf(ok.copy(callInProgress = null)))
        assertEquals(UnlockReapplyPolicy.Block.NO_WIFI, UnlockReapplyPolicy.blockOf(ok.copy(wifi = WifiState.NOT_CONNECTED)))
        assertEquals(UnlockReapplyPolicy.Block.NO_WIFI, UnlockReapplyPolicy.blockOf(ok.copy(wifi = WifiState.UNKNOWN)))
        assertEquals(UnlockReapplyPolicy.Block.NEWER_CHANGE, UnlockReapplyPolicy.blockOf(ok.copy(lastIsTheRevert = false)))
        assertEquals(UnlockReapplyPolicy.Block.NOT_OFF, UnlockReapplyPolicy.blockOf(ok.copy(wdNow = WdState.ON)))
        assertEquals("unreadable is not off", UnlockReapplyPolicy.Block.NOT_OFF, UnlockReapplyPolicy.blockOf(ok.copy(wdNow = WdState.UNKNOWN)))
    }

    @Test fun `one re-apply per boot, then nothing is put back`() {
        assertEquals(1, UnlockReapplyPolicy.MAX_REAPPLIES)
        assertTrue(UnlockReapplyPolicy.mayReapplyAfter(0))
        assertFalse(UnlockReapplyPolicy.mayReapplyAfter(1))
    }

    @Test fun `an off of our own on soon after the first unlock is the phone's revert, with no evidence of the user or a tool`() {
        fun cause(near: Boolean, ours: Boolean = true, ev: WdEvidence = WdEvidence.ABSENT) = WdAttribution.decide(
            WdEvent(value = 0, weJustSetIt = false, wifi = WifiState.CONNECTED, msSinceLastOn = 18_000, lastSeenOn = true, lastOnWasOurs = ours, nearFirstUnlock = near), ev,
        )
        assertEquals(WirelessDebuggingOffCause.OEM_UNLOCK_REVERT, cause(near = true).offCause)
        assertEquals(WdActor.ANDROID, cause(near = true).actor)
        assertEquals("outside the window it is asked about as before", WirelessDebuggingOffCause.UNKNOWN, cause(near = false).offCause)
        assertEquals("another's on proves nothing", WirelessDebuggingOffCause.UNKNOWN, cause(near = true, ours = false).offCause)
        assertTrue("it is probed for the user", WirelessDebuggingOffCause.OEM_UNLOCK_REVERT in WdAttribution.PROBED_CAUSES)
        assertFalse("the 3 s revert window is not widened", WirelessDebuggingOffCause.ANDROID_REVERT_WINDOW_MS > 3_000L)
    }

    @Test fun `the user at Settings or another tool is never the phone's revert`() {
        val user = WirelessDebuggingOffCause.of(false, false, WifiState.CONNECTED, msSinceLastOn = 18_000, lastSeenOn = true, lastOnWasOurs = true, nearFirstUnlock = true, userEvidence = true)
        assertEquals(WirelessDebuggingOffCause.USER, user)
        val tool = WirelessDebuggingOffCause.of(false, false, WifiState.CONNECTED, msSinceLastOn = 18_000, lastSeenOn = true, lastOnWasOurs = true, nearFirstUnlock = true, thirdPartyEvidence = true, userKnownAbsent = true)
        assertEquals(WirelessDebuggingOffCause.THIRD_PARTY, tool)
    }

    @Test fun `the first unlock is BOOT_COMPLETED confirmed unlocked, for 60 s`() {
        FirstUnlock.unlockedCheck = { false }
        assertFalse(FirstUnlock.onBootCompleted(context, nowElapsed = 1_000))
        assertFalse(FirstUnlock.withinRevertWindow(2_000))
        assertTrue(FirstUnlock.describe(2_000).contains("did not read unlocked"))
        FirstUnlock.unlockedCheck = { true }
        assertTrue(FirstUnlock.onBootCompleted(context, nowElapsed = 1_000))
        assertTrue(FirstUnlock.withinRevertWindow(1_000 + 18_000))
        assertTrue(FirstUnlock.withinRevertWindow(1_000 + FirstUnlock.REVERT_WINDOW_MS))
        assertFalse(FirstUnlock.withinRevertWindow(1_000 + FirstUnlock.REVERT_WINDOW_MS + 1))
        assertFalse("before the unlock is not after it", FirstUnlock.withinRevertWindow(500))
    }

    // --- Round 2 ---

    @Test fun `the re-apply needs positive evidence, the probe first, then usage events, else nothing`() {
        var looked = false
        assertEquals(UnlockReapplyEvidence.Verdict.PROBE_NOT_USER, UnlockReapplyEvidence.decide(Probe.NO) { looked = true; UnlockReapplyEvidence.Usage.USER_SEEN }.first)
        assertFalse("the probe's answer is enough", looked)
        assertEquals(UnlockReapplyEvidence.Verdict.USAGE_CLEAN, UnlockReapplyEvidence.decide(Probe.UNAVAILABLE) { UnlockReapplyEvidence.Usage.CLEAN }.first)
        assertEquals(UnlockReapplyEvidence.Verdict.USAGE_USER_SEEN, UnlockReapplyEvidence.decide(Probe.UNAVAILABLE) { UnlockReapplyEvidence.Usage.USER_SEEN }.first)
        assertEquals(UnlockReapplyEvidence.Verdict.NONE, UnlockReapplyEvidence.decide(Probe.UNAVAILABLE) { UnlockReapplyEvidence.Usage.NO_ACCESS }.first)
        assertEquals(UnlockReapplyEvidence.Verdict.NONE, UnlockReapplyEvidence.decide(Probe.UNAVAILABLE) { UnlockReapplyEvidence.Usage.FAILED }.first)
        assertTrue(UnlockReapplyEvidence.Verdict.entries.filter { it.reapply }.toSet() ==
            setOf(UnlockReapplyEvidence.Verdict.PROBE_NOT_USER, UnlockReapplyEvidence.Verdict.USAGE_CLEAN))
    }

    @Test fun `without usage access the usage look says so, never clean`() {
        // A phone's default for this op is MODE_DEFAULT (not granted; CallVault declares no PACKAGE_USAGE_STATS). Robolectric allows every op, so it is set.
        org.robolectric.Shadows.shadowOf(context.getSystemService(android.app.AppOpsManager::class.java))
            .setMode(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName, android.app.AppOpsManager.MODE_DEFAULT)
        assertEquals(UnlockReapplyEvidence.Usage.NO_ACCESS, UnlockReapplyEvidence.readUsage(context, System.currentTimeMillis()))
    }

    @Test fun `the re-apply count is kept per boot on disk`() {
        UnlockReapplyCount.forgetForTest(context)
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 9)
        assertEquals(0, UnlockReapplyCount.get(context))
        assertEquals(1, UnlockReapplyCount.increment(context))
        assertEquals("a recreated keep-alive reads the same count", 1, UnlockReapplyCount.get(context))
        android.provider.Settings.Global.putInt(context.contentResolver, "boot_count", 10)
        assertEquals("a new boot starts at 0", 0, UnlockReapplyCount.get(context))
        UnlockReapplyCount.forgetForTest(context)
    }
}
