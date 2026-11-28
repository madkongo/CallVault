/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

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

    /** How the question is posted: the notifier in production, a stand-in in a test (a failed post must be retried, not remembered as asked). */
    @Volatile internal var poster: (Context, Boolean) -> Boolean = { c, nobodyKnows -> SilentFailureNotifier.askWirelessDebuggingTurnedOff(c, nobodyKnows) }

    /** Posts the question unless it was already put for this ASKING. [nobodyKnows]: the "we cannot tell who did it" wording. True when it was posted. */
    fun askOnce(context: Context, ledger: WdLedger = WdLedger.of(context), nobodyKnows: Boolean): Boolean {
        if (ledger.askedForCurrent) return false
        // The upgrade burst (a question migrated from the old flag, then a real unknown off a minute later) asks the user once, not twice.
        if (ledger.askedWithin(RATE_LIMIT_MS)) { ledger.markAsked(posted = false); return false }
        val posted = runCatching { poster(context, nobodyKnows) }
            .onFailure { AppLogger.w(TAG, "Could not post the Wireless debugging question: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (!posted) {
            // Not marked: nothing was put to the user, so the next watch start or unknown off tries again. Said once per failure, in words.
            // Said once per question, not at every retry (decision key: the question).
            if (ledger.markPostFailureSaid()) runCatching { TransportTimeline.event(context, "Wireless debugging: the question about who switched it off could not be posted (notifications blocked?); it is tried again") }
            return false
        }
        // Marked only after the post succeeded.
        ledger.markAsked()
        runCatching { TransportTimeline.event(context, "Wireless debugging: asked the user who switched it off (${if (nobodyKnows) "nothing explains it" else "a Wi-Fi change was near"})") }
        return true
    }

    /** An ASKING that was never put to the user (migrated from the old flag, or its process died first): asked now. */
    fun askIfDue(context: Context): Boolean {
        val ledger = WdLedger.of(context)
        return ledger.wish == UserWdWish.ASKING && askOnce(context, ledger, nobodyKnows = true)
    }
}
