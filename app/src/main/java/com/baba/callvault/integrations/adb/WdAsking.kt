/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.AppLogger

/**
 * The question behind [UserWdWish.ASKING] (BabApps #434): the switch went off and nothing proves who did it, so CallVault writes nothing and
 * asks. Once per ASKING: [WdLedger.askedForCurrent] is persisted, so a restart does not ask again, and an old flag migrated to ASKING is asked about
 * once, when the watch next starts.
 */
object WdAsking {
    private const val TAG = "CV:WdAsking"

    /** A question posted this recently stands for any new one: the notification is the same and still on screen. */
    const val RATE_LIMIT_MS = 10 * 60 * 1000L

    /** Posts the question unless it was already put for this ASKING. [nobodyKnows]: the "we cannot tell who did it" wording. True when it was posted. */
    fun askOnce(context: Context, ledger: WdLedger = WdLedger.of(context), nobodyKnows: Boolean): Boolean {
        if (ledger.askedForCurrent) return false
        // The upgrade burst (a question migrated from the old flag, then a real unknown off a minute later) asks the user once, not twice.
        if (ledger.askedWithin(RATE_LIMIT_MS)) { ledger.markAsked(posted = false); return false }
        ledger.markAsked()
        val posted = runCatching { SilentFailureNotifier.askWirelessDebuggingTurnedOff(context, nobodyKnows) }
            .onFailure { AppLogger.w(TAG, "Could not post the Wireless debugging question: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        runCatching { TransportTimeline.event(context, "Wireless debugging: asked the user who switched it off (${if (nobodyKnows) "nothing explains it" else "a Wi-Fi change was near"})") }
        return posted
    }

    /** An ASKING that was never put to the user (migrated from the old flag, or its process died first): asked now. */
    fun askIfDue(context: Context): Boolean {
        val ledger = WdLedger.of(context)
        return ledger.wish == UserWdWish.ASKING && askOnce(context, ledger, nobodyKnows = true)
    }
}
