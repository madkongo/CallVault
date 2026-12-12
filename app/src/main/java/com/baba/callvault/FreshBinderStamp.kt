/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import android.content.Context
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

    fun readArmed(service: IRecorderService): Armed {
        val answer = (BoundedCall.run(BoundedName.VOIP_ARMED_READ, READ_CAP_MS) {
            service.diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null)
        } as? BoundedResult.Done)?.value
        return when (answer) {
            "1" -> Armed.YES
            "0" -> Armed.NO
            else -> Armed.UNKNOWN
        }
    }

    /** Stamps through [stamp] at [now] unless [service] was already armed. Never throws: a failed read is an unknown one. */
    fun noteReplay(context: Context, service: IRecorderService, now: Long, stamp: (Long) -> Unit) {
        val armed = runCatching { readArmed(service) }.getOrDefault(Armed.UNKNOWN)
        if (armed == Armed.YES) return
        if (armed == Armed.UNKNOWN) runCatching { CallEndLog.record(context, SafeLine.of(CallEndLines.RC_VOIP_ARMED_UNKNOWN)) }
        stamp(now)
    }
}
