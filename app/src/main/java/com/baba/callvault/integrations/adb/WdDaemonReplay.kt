/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.server.WdWatchRecord
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines

/**
 * Applies the recorder's records of changes made while the app was dead, through the SAME rule table as a live change ([WdAttribution.decide]), to the ledger.
 * Android's line beats "user seen" only through that table; a tool plus the user is asked; an ON with no third-party facts never ends a question.
 * Never writes the switch: the only effects are the ledger, the proof flags and the question.
 */
object WdDaemonReplay {
    /** The recorder stamps a change when its poll sees it, up to one poll (5 s) after it happened. */
    private const val SEEN_LIVE_SLACK_MS = 6_000L

    fun apply(app: Context, changes: List<WdWatchRecord>, settingsHashes: Set<String> = settingsHashes(app)): Int {
        val ledger = WdLedger.of(app)
        // What the ledger knew BEFORE this batch (a change applied below must not make the next record look old).
        val lastChange = ledger.lastChange
        val wishAt = ledger.wishChangedAt()
        for (r in changes) {
            // A change the app already saw live (same boot, same clock, within one poll of it) is not new: the live handler did it.
            if (lastChange != null && lastChange.bootCount == r.boot && r.elapsed <= lastChange.atElapsed + SEEN_LIVE_SLACK_MS) continue
            // The user's own answer (or any later move of the wish) is newer than this record: the record may add a fact but never move the wish back over it.
            val wishIsNewer = wishAt != null && wishAt.first == r.boot && r.elapsed <= wishAt.second
            val verdict = WdAttribution.decide(WdDaemonRecords.eventOf(app, r), WdDaemonRecords.evidenceOf(r, settingsHashes))
            if (r.value == 1) {
                ledger.recordChange(1, verdict.actor, "switched on (the recorder's record)")
                WirelessDebuggingReading.recordOff(app, nonUser = false) // on again: the next off starts unaccounted for
                val wish = WdAttribution.wishAfterOn(verdict.actor, ledger.wish)
                if (wish != ledger.wish && !wishIsNewer) ledger.setWish(wish, SafeLine.of(WdLines.WHY_RECORDS_SWITCHED_ON))
                continue
            }
            val cause = verdict.offCause ?: WirelessDebuggingOffCause.UNKNOWN
            ledger.recordChange(0, verdict.actor, "off, ${cause.name} (the recorder's record)")
            WirelessDebuggingReading.recordOff(app, nonUser = WirelessDebuggingReading.isProofOfNonUserOff(cause))
            when (cause) {
                WirelessDebuggingOffCause.USER -> {
                    val wish = WdAttribution.wishAfterSettle(cause, WirelessDebuggingSettledVerdict.USER, ledger.wish)
                    if (wish != ledger.wish && !wishIsNewer) ledger.setWish(wish, SafeLine.of(WdLines.WHY_RECORDS_SWITCHED_OFF))
                }
                WirelessDebuggingOffCause.UNKNOWN, WirelessDebuggingOffCause.OFF_WHILE_ALREADY_OFF, WirelessDebuggingOffCause.THIRD_PARTY ->
                    if (!wishIsNewer) ShutdownWdHook.askForGapOff(app, SafeLine.of(WdLines.WHY_RECORDS_UNEXPLAINED))
                else -> Unit // ours, or Android's by its own logged line
            }
        }
        return changes.size
    }

    /** The hashes of the packages that answer the developer-settings intent: where the user switches it by hand. */
    fun settingsHashes(app: Context): Set<String> = RecorderWdEvidence.settingsPackages(app).map { WdWatchRecord.focusPackage(it) }.toSet()
}
