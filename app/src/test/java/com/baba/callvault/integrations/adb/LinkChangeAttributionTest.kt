/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit #10, owner rule: a real user switch-off is never read as Android's. */
class LinkChangeAttributionTest {
    @Test fun `screen off or locked plus a real network change just before is Android's`() {
        assertEquals(OffAttribution.ANDROID, LinkChangeAttribution.decide(screenOffOrLockedAtOff = true, realNetworkChangeBeforeOff = true))
    }

    @Test fun `screen on and unlocked with a real network change nearby is asked, never assumed`() {
        assertEquals(OffAttribution.ASK_USER, LinkChangeAttribution.decide(screenOffOrLockedAtOff = false, realNetworkChangeBeforeOff = true))
    }

    @Test fun `no real network change is the user's whatever the screen did`() {
        assertEquals(OffAttribution.USER, LinkChangeAttribution.decide(true, false))
        assertEquals(OffAttribution.USER, LinkChangeAttribution.decide(false, false))
    }

    private fun src(rel: String) = listOf("src/main/java/com/baba/callvault/$rel", "app/src/main/java/com/baba/callvault/$rel")
        .map(::File).first { it.exists() }.readText()

    @Test fun `the observer reads the screen at the moment of the off and the settle step applies the rule`() {
        val svc = src("services/recording/DaemonKeepAliveService.kt") + src("services/recording/WdChangeHandler.kt") + src("services/recording/WdOffSettler.kt")
        val handler = src("services/recording/WdChangeHandler.kt")
        val off = GuardKit.blockFrom(handler, handler.indexOf("WirelessDebuggingOffCause.USER, WirelessDebuggingOffCause.UNKNOWN -> {"))
        assertTrue(off.contains("OffMoment("))
        val settleSrc = src("services/recording/WdOffSettler.kt")
        val settle = GuardKit.blockFrom(settleSrc, settleSrc.indexOf("override fun run() {"))
        assertTrue(settle.contains("LinkChangeAttribution.decide("))
        assertTrue(settle.contains("OffAttribution.ASK_USER"))
        // The question goes up once per off through WdAsking (BabApps #434), which posts it with the notifier.
        assertTrue(settle.contains("askOnce(ledger, unknownCause = false)"))
        assertTrue(settleSrc.contains("WdAsking.askOnce("))
        assertTrue(src("integrations/adb/WdAsking.kt").contains("askWirelessDebuggingTurnedOff"))
        assertTrue("foreground app must play no part", !svc.contains("ForegroundAtOff"))
    }

    @Test fun `the question notification offers yes keep it off and no turn it back on, the latter through the user-request receiver`() {
        val n = src("system/health/SilentFailureNotifier.kt")
        assertTrue(n.contains("fun askWirelessDebuggingTurnedOff"))
        assertTrue(n.contains("WirelessDebuggingActionReceiver.pendingIntent("))
        assertTrue(n.contains("WirelessDebuggingActionReceiver.keepOffPendingIntent("))
    }
}
