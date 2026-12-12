/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines
import java.util.concurrent.atomic.AtomicReference

/** The call-listener outcomes as always-on lines (G12-A3, BabApps #442): the class of a failure only, once per change. */
internal object CallListenerLines {

    private val lastFailure = AtomicReference<String?>(null)

    fun registered(context: Context) {
        lastFailure.set(null)
        runCatching { TransportTimeline.event(context, SafeLine.of(CallLines.CALL_LISTENER_REGISTERED)) }
    }

    fun failed(context: Context, e: Throwable) {
        val failure = e.javaClass.simpleName
        if (lastFailure.getAndSet(failure) == failure) return
        runCatching { TransportTimeline.event(context, SafeLine.of(CallLines.CALL_LISTENER_FAILED, Arg.cls(e))) }
    }

    internal fun forgetForTest() = lastFailure.set(null)
}
