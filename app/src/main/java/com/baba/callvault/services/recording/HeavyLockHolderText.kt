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

/**
 * The heavy ADB lock's holder, as the lock writes it (`"<what> on <thread>"`, HeavyAdbLock.enter), turned into a typed line (BabApps #484 R3).
 * The lock is OUR text, so it is parsed against the closed set of `what` words its callers pass, never skeletoned. A holder that is not
 * one of them reads "another holder" and says nothing of its text.
 */
internal object HeavyLockHolderText {

    private const val ON = " on "

    private val KNOWN: Map<String, KeepAliveLines> = mapOf(
        "the daemon launch" to KeepAliveLines.LH_DAEMON_LAUNCH,
        "post-start work" to KeepAliveLines.LH_POST_START,
        "the update install" to KeepAliveLines.LH_UPDATE_INSTALL,
        "arming the loopback listener" to KeepAliveLines.LH_LOOPBACK_ARM,
        "closing the loopback listener" to KeepAliveLines.LH_LOOPBACK_CLOSE,
        "restarting Shizuku" to KeepAliveLines.LH_SHIZUKU_RESTART,
    )

    /** `null` is "no holder was named" (the byte-identical `unknown holder`). */
    fun line(holder: String?): SafeLine {
        if (holder == null) return SafeLine.of(KeepAliveLines.LH_UNKNOWN)
        val cut = holder.indexOf(ON)
        if (cut < 0) return SafeLine.of(KeepAliveLines.LH_OTHER)
        val template = KNOWN[holder.substring(0, cut)] ?: return SafeLine.of(KeepAliveLines.LH_OTHER)
        return SafeLine.of(template, Arg.threadName(holder.substring(cut + ON.length)))
    }
}
