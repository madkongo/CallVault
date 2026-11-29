/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * What to do with the last invalidated track when no replacement follows: stop it, close its control
 * block, then start collecting the proxy, in that order (the order the successful rebuild uses for the
 * old track). Parameterised on the three actions so the order is testable without a binder.
 */
object LastTrackRelease {
    data class Outcome(val stopAccepted: Boolean?, val mapClosed: Boolean, val collectStarted: Boolean) {
        override fun toString() =
            "stop accepted=${stopAccepted ?: "no track"}, cblk closed=$mapClosed, collection started=$collectStarted"

        /** The always-on line for this outcome. */
        fun safeLine(): SafeLine = when (stopAccepted) {
            null -> SafeLine.of(MiscLines.HO_LAST_TRACK_NO_TRACK, Arg.flag(mapClosed), Arg.flag(collectStarted))
            else -> SafeLine.of(MiscLines.HO_LAST_TRACK, Arg.flag(stopAccepted), Arg.flag(mapClosed), Arg.flag(collectStarted))
        }
    }

    fun <B : Any, C : Any> run(
        track: B?,
        map: C?,
        stop: (B) -> Boolean,
        closeMap: (C) -> Unit,
        collect: (B) -> Unit,
    ): Outcome {
        val accepted = track?.let { runCatching { stop(it) }.getOrDefault(false) }
        val closed = map != null && runCatching { closeMap(map) }.isSuccess
        val collecting = track != null && runCatching { collect(track) }.isSuccess
        return Outcome(accepted, closed, collecting)
    }
}
