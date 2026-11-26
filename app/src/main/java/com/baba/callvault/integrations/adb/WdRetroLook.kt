/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.system.health.SilentFailureNotifier

/**
 * The look back at an off that nothing could explain while no recorder was there to look (BabApps #434, G04-A): the first recorder that comes
 * up within [WINDOW_MS] is asked what it saw around the time of the off. Positive evidence of Android or of another tool settles the question
 * without a tap and puts the user's wish back as it was before the question. Nothing found keeps the question; the look is made once.
 */
object WdRetroLook {
    const val WINDOW_MS = 10 * 60 * 1000L

    /** Blocking (it asks the recorder): off the main thread. True when the held off was settled. */
    fun run(context: Context): Boolean {
        val ledger = WdLedger.of(context)
        val at = ledger.retroEvidenceAt() ?: return false
        val age = SystemClock.elapsedRealtime() - at
        // One look: whatever it finds, the held off is let go.
        ledger.holdForRetroEvidence(0L)
        if (age !in 0..WINDOW_MS || ledger.wish != UserWdWish.ASKING) return false
        // A newer change of the switch makes the older off history: nothing is looked back at, and nothing is recorded over the newer value.
        if (ledger.hasChangeNewerThan(at)) {
            TransportTimeline.event(context, "Wireless debugging: the switch changed again since the unexplained off; the look back is dropped")
            return false
        }
        val evidence = RecorderWdEvidence.read(context, System.currentTimeMillis() - age, screenOffOrLocked = null)
        if (evidence.isAbsent) {
            TransportTimeline.event(context, "Wireless debugging: the look back at the unexplained off had no recorder answer; the question stands")
            return false
        }
        // The look back settles on ONE thing: the measured system-log line proves Android disabled WD for a network change. A third-party fact never settles it:
        // the screen and the focus at the time of the off are not known now, so "the user was not at Settings" cannot be shown.
        val settledBy = if (evidence.networkChange == Probe.YES) WdActor.ANDROID else run {
            TransportTimeline.event(context, "Wireless debugging: the look back found no network-change line (${WdEvidence.describe(evidence)}); the question stands")
            return false
        }
        // Checked again after the probe: a change that arrived meanwhile is newer than what was looked at.
        if (ledger.hasChangeNewerThan(at)) return false
        // Not the user's act, so the wish goes back to what it was before the question: one atomic step, so an answer that arrived meanwhile is never overwritten.
        if (!ledger.setWishIf(UserWdWish.ASKING, ledger.wishBeforeAsking, "the look back explained the off")) return false
        if (!ledger.hasChangeNewerThan(at)) ledger.recordChange(0, settledBy, "looked back: ${settledBy.name}")
        runCatching { SilentFailureNotifier.clearWirelessDebuggingQuestion(context) }
        TransportTimeline.event(context, "Wireless debugging: the look back explains the off ($settledBy); the question is withdrawn and nothing was held against the user")
        return true
    }
}
