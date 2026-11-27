/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import androidx.annotation.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap

/**
 * Services whose WAV probe was ALSO refused with a 400 in this process session (G10 §5.2, r3 L1): a service that answers
 * a bare 400 for a reason that is not the format (a bad language parameter, say) would otherwise cost one extra WAV
 * pass-1 upload on every recording. Keyed by address, model and language, so a change of any of them probes again.
 *
 * In memory only, on purpose: it never outlives the process, so a new session probes once again (a service can be fixed).
 */
internal object WavProbeVerdicts {

    private val refused: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun keyOf(endpoint: CloudEndpoint, language: String?): String =
        "${endpoint.transcriptionsUrl}|${endpoint.model}|${CloudTranscriptionClient.isoLanguage(language).orEmpty()}"

    fun isRefused(key: String): Boolean = key in refused

    fun noteRefused(key: String) {
        refused += key
    }

    @VisibleForTesting
    fun resetForTest() = refused.clear()
}
