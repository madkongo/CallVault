/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import com.baba.callvault.server.CaptureLevels
import com.baba.callvault.server.SessionKeyedHolder

/**
 * What the carrier capture measured, waiting for the call-end code (review N28), keyed by the capture session (BabApps N2-050).
 *
 * The handoff encoder (app process) publishes it itself; for the direct capture the app reads it out of the
 * recorder's diagnostics after the stop and publishes it here. Each call takes only its own entry, so one call's levels can
 * never judge the next call.
 */
object CapturedCaptureLevels {

    private val holder = SessionKeyedHolder<CaptureLevels>()

    fun clear(session: Long) = holder.clear(session)

    fun publish(session: Long, levels: CaptureLevels) = holder.publish(session, levels)

    /** The levels of [session]'s capture, once. */
    fun take(session: Long): CaptureLevels? = holder.take(session)
}
