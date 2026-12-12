/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.utils

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines

/** Which wrapped platform or hook call failed. Typed, so the always-on line carries a code and never a name or a URI. */
enum class PlaybackOp {
    START_SERVICE, START_FOREGROUND, STOP_FOREGROUND, STOP_SELF, NOTIFY, CANCEL, CHANNEL, SESSION, SESSION_RELEASE,
    RECEIVER_REGISTER, RECEIVER_UNREGISTER, MODE_LISTENER, CONTROLLER, MERGE_HOOK, LABEL, CATALOG_WATCH,
}

/**
 * The one way a playback-notice call that can fail is run (GitHub #96, BabApps #536, review R2-M4): it never throws, and a
 * failure writes the always-on line PLAYBACK_NOTICE_CALL_FAILED(op, class), which exists with debug logging off.
 */
object PlaybackLog {

    /** Where the line goes. The app's always-on log; a test swaps it. */
    @Volatile
    internal var sink: (Context, SafeLine) -> Unit = { context, line -> CallEndLog.record(context, line) }

    fun record(context: Context, line: SafeLine) {
        runCatching { sink(context, line) }
    }

    fun callFailed(context: Context, op: PlaybackOp, t: Throwable) {
        record(context, SafeLine.of(UiLines.PLAYBACK_NOTICE_CALL_FAILED, Arg.code(op), Arg.cls(t)))
    }

    /** Runs [block]; on an exception logs it and returns null. Never throws (an Error is not caught). */
    inline fun <T> guard(context: Context, op: PlaybackOp, block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        callFailed(context, op, e)
        null
    }

    /** [guard] for a block with no result: true when it ran without throwing. */
    inline fun ran(context: Context, op: PlaybackOp, block: () -> Unit): Boolean {
        var ok = false
        guard(context, op) { block(); ok = true }
        return ok
    }
}
