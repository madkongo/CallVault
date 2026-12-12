/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.SharedPreferences

/**
 * Remembers which cloud endpoint refused the recording's own container (Ogg or M4A) so the next recording goes
 * straight to WAV instead of uploading the whole file first and being refused again (review 2026-11-20, R21).
 *
 * Keyed by address and model: changing either one is a new service and starts clean. Lives in its own small preferences
 * file.
 *
 * The mark can clear (G10 §5.2): [RECHECK_AFTER_MS] after it was set, [check] answers [Mark.RECHECK_DUE] and the next
 * recording tries its own container once: success clears the mark, a positive format refusal sets it again (so at most
 * one container probe a day while refused). A clock moved back (a negative age) is RECHECK_DUE too, never "refused for
 * ever". [EXPIRY_MS] stays as the outer bound, after which the mark is ignored.
 */
class ContainerRefusals(
    private val prefs: SharedPreferences,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    /** What the mark says for [endpoint]. */
    enum class Mark {
        /** Never marked, cleared, or past [EXPIRY_MS]: the container is tried. */
        NOT_MARKED,

        /** Marked less than [RECHECK_AFTER_MS] ago: WAV, no container upload first. */
        REFUSED,

        /** Marked at least [RECHECK_AFTER_MS] ago, or the clock moved back: the container is tried once again. */
        RECHECK_DUE,
    }

    fun check(endpoint: CloudEndpoint): Mark {
        val since = prefs.getLong(keyOf(endpoint), 0L)
        if (since <= 0L) return Mark.NOT_MARKED
        val age = nowMs() - since
        return when {
            age < 0L -> Mark.RECHECK_DUE
            age > EXPIRY_MS -> Mark.NOT_MARKED
            age >= RECHECK_AFTER_MS -> Mark.RECHECK_DUE
            else -> Mark.REFUSED
        }
    }

    fun markRefused(endpoint: CloudEndpoint) {
        prefs.edit().putLong(keyOf(endpoint), nowMs()).apply()
    }

    /** The recording's own container was accepted: one unrelated 400 must not keep this service on WAV for a week. */
    fun noteContainerWorked(endpoint: CloudEndpoint) {
        if (prefs.contains(keyOf(endpoint))) clear(endpoint)
    }

    fun clear(endpoint: CloudEndpoint) {
        prefs.edit().remove(keyOf(endpoint)).apply()
    }

    private fun keyOf(endpoint: CloudEndpoint): String = "${endpoint.transcriptionsUrl}|${endpoint.model}"

    companion object {
        const val PREFS_NAME = "cloud_container_refusals"
        const val EXPIRY_MS = 7L * 24 * 60 * 60 * 1000

        /** 📐 One container probe a day while refused: at most one wasted upload of up to 1.8 MB a day. */
        const val RECHECK_AFTER_MS = 24L * 60 * 60 * 1000
    }
}
