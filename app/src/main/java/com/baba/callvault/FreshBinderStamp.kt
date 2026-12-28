/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.VoipAudioPolicy
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines

/**
 * BabApps #562 round 2, fix 3. A replayed delivery runs after the application's start, possibly after a call rang. Stamping "the recorder came up now" then
 * would judge a call detected before the stamp a late start, even for a recorder that kept its VoIP policy while the app was dead (a two-sided recording
 * judged a failure). So a replay asks the recorder, BEFORE it is armed again, whether its policy is already registered, and stamps only when it was not.
 * An answer that is missing, odd or late (an older recorder refuses the key and answers null) is unknown, and unknown stamps as before: the strict check.
 */
internal object FreshBinderStamp {
    private const val READ_CAP_MS = 1_500L

    enum class Armed { YES, NO, UNKNOWN }

    /** Bounded by [READ_CAP_MS]; a read that hangs, is busy behind a hung one, throws or finds no thread is UNKNOWN, and BoundedCall says why on [log]. */
    fun readArmed(service: IRecorderService, log: (SafeLine) -> Unit): Armed {
        val answer = (BoundedCall.run(BoundedName.VOIP_ARMED_READ, READ_CAP_MS, log) {
            service.diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null)
        } as? BoundedResult.Done)?.value
        return when (answer) {
            "1" -> Armed.YES
            "0" -> Armed.NO
            else -> Armed.UNKNOWN
        }
    }

    /**
     * Stamps through [stamp] unless [service] was already armed. The time is read from [clock] AFTER the read (round 3, F5), right before the arm that
     * follows, so the stamp is never earlier than that arm: a call detected while the read ran is still judged against it. Never throws for the read:
     * a failed read is an unknown one.
     */
    fun noteReplay(context: Context, service: IRecorderService, clock: () -> Long = { SystemClock.elapsedRealtime() }, stamp: (Long) -> Unit) {
        val tell: (SafeLine) -> Unit = { line -> runCatching { CallEndLog.record(context, line) } }
        val armed = runCatching { readArmed(service, tell) }.getOrDefault(Armed.UNKNOWN)
        if (armed == Armed.YES) return
        if (armed == Armed.UNKNOWN) tell(SafeLine.of(CallEndLines.RC_VOIP_ARMED_UNKNOWN))
        stamp(clock())
    }
}
