/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines

/** The always-on line for a request [HttpsOnly] refused (W3-G13 §2.5): its cause word only, never a host or a URL. */
object HttpsRefusalLog {

    fun record(context: Context, cause: HttpsOnly.RefusalCause) {
        CallEndLog.record(context, SafeLine.of(CallEndLines.HTTPS_REFUSED, Arg.code(cause)))
    }

    /**
     * Called once at app start: from then on every refusal reaches the always-on log, and `localhost` is resolved by the
     * bounded platform lookup (security r1 LOW-4). Assignments only.
     */
    fun install(context: Context) {
        val app = context.applicationContext
        HttpsOnly.refusalLog = HttpsOnly.RefusalLog { cause -> record(app, cause) }
        HttpsOnly.loopbackResolver = CustomServerNet.resolver
    }
}
