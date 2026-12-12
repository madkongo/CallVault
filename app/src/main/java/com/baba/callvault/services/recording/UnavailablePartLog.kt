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
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import java.util.concurrent.ConcurrentHashMap

/**
 * The always-on line for a part a service went on without (see [buildOptionalPart]), written once per process.
 *
 * AppLogger's line only reaches a report when debug logging is on. A keep-alive running without app-call detection is
 * a failure the user never sees otherwise, so every debug report must carry it, logging on or off.
 */
internal object UnavailablePartLog {

    private val reported: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * "app-call detection unavailable: NoClassDefFoundError (...)": the error's class and the facts of its first frame, never a stack
     * or a message. App-call detection is the only part the keep-alive goes on without, so its words are the template's.
     */
    fun line(failure: Throwable): SafeLine = SafeLine.of(KeepAliveLines.UP_APP_CALL, Arg.failure(failure))

    /** Hands [write] the line for the part named [what], the first time [what] fails in this process only ([what] is the once-key). */
    fun recordOnce(what: String, failure: Throwable, write: (SafeLine) -> Unit) {
        if (reported.add(what)) write(line(failure))
    }
}
