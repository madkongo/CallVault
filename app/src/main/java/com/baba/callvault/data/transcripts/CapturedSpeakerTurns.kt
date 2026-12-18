/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import com.baba.callvault.server.SessionKeyedHolder

/**
 * Speaker turns detected in the **app** process, waiting to be stored when the call is catalogued.
 *
 * There are two capture paths and only one of them belongs to the daemon. With resilient recording
 * on, the daemon hands its `AudioRecord` to the app and the stereo frames pass through
 * `HandoffEncoder` instead, so the daemon has no session to ask. That is exactly what happened on the OP12: turns were
 * never collected on any call, because the phone always took the handoff path.
 *
 * Keyed by the capture session (BabApps N2-050): the encoder finishes on its own thread and the turns are collected later, in a
 * coroutine that knows the display name, and a call can start in between. Each call takes only its own entry, so a stale value
 * can never be attached to a later recording, and a discarded call's turns are never taken by the next one.
 */
object CapturedSpeakerTurns {

    private val holder = SessionKeyedHolder<String>()

    /** Forgets the entry of [session], when a capture it measured is thrown away. */
    fun clear(session: Long) = holder.clear(session)

    /** Records what this capture heard, encoded by `SpeakerTurnCodec`. */
    fun publish(session: Long, encoded: String) = holder.publish(session, encoded)

    /** Diagnostics must leave late turns for collection. */
    internal fun peek(session: Long): String = holder.peek(session).orEmpty()

    /** Returns [session]'s turns and forgets them, or an empty string when there are none. */
    fun take(session: Long): String = holder.take(session).orEmpty()
}
