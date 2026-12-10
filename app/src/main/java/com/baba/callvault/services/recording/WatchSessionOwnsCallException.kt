/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * The recorder's call watch records this carrier call (design 2026-12-10 §5.4 "App side"). The same silent stand-down as
 * [OrphanSessionKeptException]: the start chain ends (no fallback start path), nothing is shown, and no stop of any kind is sent.
 */
class WatchSessionOwnsCallException : OrphanSessionKeptException("The recorder's call watch records this call; nothing started") {
    companion object {
        /** No claim, no daemon flag, no liveness poll, no fallback path, no stop at the end: only the one always-on line. */
        fun logged(context: Context, startPathWord: CallLines): WatchSessionOwnsCallException {
            CallEndLog.record(context, SafeLine.of(CallLines.ENG_START_WATCH_HAS_IT, CallWords.word(startPathWord)))
            return WatchSessionOwnsCallException()
        }
    }
}
