/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import com.baba.callvault.server.SessionKeyedHolder

/** A stretch of a recording that was NOT captured (a takeover's gap), in ms on the file's own timeline (G02-D2, BabApps #400, r2 H3). */
data class CapturedGap(val startMs: Long, val lengthMs: Long)

/**
 * The gaps of this capture session's file, waiting for the call-end code, which writes them into the details file's `callvault.gaps[]`. Keyed by
 * the capture session like [CapturedCaptureLevels] (N2-050): the encoder publishes at its finish, the call end takes only its own call's entry, so
 * a stale list can never be attached to a later recording. Nothing is published for a recording without a gap.
 */
object CapturedGaps {
    private val holder = SessionKeyedHolder<List<CapturedGap>>()
    private val unchecked = SessionKeyedHolder<Boolean>()

    fun clear(session: Long) { holder.clear(session); unchecked.clear(session) }

    /**
     * The takeover's both-sides check never passed for this call's takeover (the call ended, or the check failed, first), so the audio after the first
     * gap was not checked. Read by every step of the call's end that tells the user ([uncheckedNow]); it is not taken, so the notice, the Home card and the
     * log all see it.
     */
    fun markUnchecked(session: Long) = unchecked.publish(session, true)

    fun uncheckedNow(session: Long): Boolean = unchecked.peek(session) == true

    fun publish(session: Long, gaps: List<CapturedGap>) = holder.publish(session, gaps)

    /** [session]'s gaps, once; empty when there are none. */
    fun take(session: Long): List<CapturedGap> = holder.take(session).orEmpty()
}
