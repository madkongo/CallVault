/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallSwitchLines

/**
 * What one mid-call switch to the app-call capture did (BabApps #701), said in ONE always-on line on every way out of it, the thrown one included. The switch
 * throws the first seconds of the recording away, and its result was in the debug log only. One object per switch, used on the switch's own thread.
 */
internal class MixSwitchTrail(private val reason: WifiCallRoute.Reason) {
    enum class Exit {
        /** Nothing was touched: the call was ending before the switch began. */
        CALL_ENDING,
        /** Nothing was touched: the switch began too late. */
        PAST_WINDOW,
        /** The first capture did not confirm its stop, so it stays the call's recording. */
        FIRST_CAPTURE_KEPT,
        MIX_STARTED,
        CARRIER_RESTARTED,
        /** The first capture is gone and nothing replaced it. */
        NOTHING_STARTED,
        THREW,
    }

    enum class From { NOT_REACHED, HANDOFF, DAEMON, LOCAL }

    var from: From = From.NOT_REACHED
    var exit: Exit = Exit.THREW
    /** How much of the first capture was thrown away; null when its clock had not started. */
    var discardedMs: Long? = 0L

    /** The last failure on the way: a replacement that did not start, or what the switch itself threw. */
    var failure: Throwable? = null

    fun line(callEnding: Boolean): SafeLine = SafeLine.of(
        CallSwitchLines.MIX_SWITCH_DONE, Arg.code(from), Arg.code(reason), Arg.code(exit), discardedMs?.let { Arg.ms(it) } ?: Arg.code(NoClock.UNKNOWN), Arg.flag(exit == Exit.MIX_STARTED),
        Arg.flag(exit == Exit.CARRIER_RESTARTED), Arg.flag(callEnding), Arg.line(failure?.let { SafeLine.of(CallSwitchLines.MIX_SWITCH_FAILURE, Arg.failure(it)) } ?: SafeLine.of(CallSwitchLines.MIX_SWITCH_NO_FAILURE)),
    )

    private enum class NoClock { UNKNOWN }
}
