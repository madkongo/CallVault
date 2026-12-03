/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.services.recording.callswitch.CarrierUidSet

/** What a K1 takeover with `source=COMPOSITE` needs from the app: which VOICE_CALL channel is the user's, and the carrier uid set. */
internal class CompositeSpec(val nearChannel: Int, val uids: CarrierUidSet)

/**
 * The text forms of the composite's inputs (G02-D3 design §4.1, §2.3). The user's channel is the app's learned channel map: the recorder cannot know it, and a
 * wrong guess would put the sink over the user's own side, so a call without it is refused (never defaulted).
 *
 *  - K1: `takeOverCapture(source = "COMPOSITE;near=1;uids=1000,1001;ims=1")`.
 *  - A switch, probe or candidate call: `target = "SINK;near=1;uids=1000,1001;ims=1"` (the tail after the first `;`).
 */
internal object CompositeSource {
    const val KEY = "COMPOSITE"

    fun isComposite(source: String?): Boolean = source != null && (source == KEY || source.startsWith("$KEY;"))

    fun encode(nearChannel: Int, uids: CarrierUidSet): String = "$KEY;near=$nearChannel;${uids.encode()}"

    /** Null for anything that is not a complete, well-formed COMPOSITE source (the takeover then refuses with BAD_ARGS before it releases anything). */
    fun parse(source: String?): CompositeSpec? {
        if (!isComposite(source)) return null
        val tail = source!!.substringAfter(';', "")
        val near = nearOf(tail) ?: return null
        val uids = CarrierUidSet.decode(withoutNear(tail)) ?: return null
        return CompositeSpec(near, uids)
    }

    /** `near=0|1` anywhere in a `;`-separated tail; null when absent or not exactly 0 or 1. */
    fun nearOf(tail: String?): Int? {
        val part = tail?.split(';')?.firstOrNull { it.startsWith("near=") } ?: return null
        return when (part.removePrefix("near=")) { "0" -> 0; "1" -> 1; else -> null }
    }

    /** [tail] without its `near=` part, for [CarrierUidSet.decode]. */
    fun withoutNear(tail: String?): String? = tail?.split(';')?.filterNot { it.startsWith("near=") }?.joinToString(";")
}
