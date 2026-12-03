/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import com.baba.callvault.server.SessionKeyedHolder
import com.baba.callvault.services.recording.callswitch.SourceSpan

/**
 * What the recorder's composite said about one capture session, read once at the call's release while the recorder is still the one the call started on (G02-D3 r4): the
 * `composite_trace` dump (the route turns it into the tester's lines at the call's end). Keyed by the capture session, like [CapturedGaps], so a stale dump is never attached to a later call.
 */
object CapturedCompositeTrace {
    private val holder = SessionKeyedHolder<String>()

    fun publish(session: Long, dump: String) = holder.publish(session, dump)

    /** [session]'s dump, once; null when there is none. */
    fun take(session: Long): String? = holder.take(session)
}

/**
 * The source spans of a call whose far source changed (design §4.6): the route publishes them at its end, the details file's `callvault.sources[]` takes them. Nothing is
 * published for a call that never switched (the key is then absent).
 */
object CapturedSources {
    private val holder = SessionKeyedHolder<List<SourceSpan>>()

    fun publish(session: Long, spans: List<SourceSpan>) { if (spans.isNotEmpty()) holder.publish(session, spans) }

    fun take(session: Long): List<SourceSpan> = holder.take(session).orEmpty()
}
