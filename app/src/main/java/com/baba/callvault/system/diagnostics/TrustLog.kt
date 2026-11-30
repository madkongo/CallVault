/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.content.Context
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.HeldCause
import com.baba.callvault.server.SecurityLast
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines

/** The app-side always-on line of the recorder's trust (W3-G13 §17.3): one typed line on the transport timeline, outside server/, which is the recorder's own code. */
object TrustLog {
    fun event(context: Context, line: SafeLine) = TransportTimeline.event(context, line)

    /** What the recorder refused or held back since it started, once per held binder: words only, no number, no caller, no package (round 1, finding 9). */
    internal fun securityLast(context: Context, s: SecurityLast.Summary) = event(
        context,
        SafeLine.of(SetupLines.TR_RECORDER_REFUSALS, Arg.code(s.refusedTransactions), Arg.code(s.identityTimeouts), Arg.code(s.refusedDeliveries), Arg.code(s.heldDeliveries), Arg.code(s.clientApp)),
    )

    /** A recorder that started but held or refused its delivery, and the one word why (round 2, finding 2). */
    internal fun launchHeld(context: Context, word: HeldCause.Word) = event(context, SafeLine.of(SetupLines.TR_LAUNCH_HELD, Arg.code(word)))
}
