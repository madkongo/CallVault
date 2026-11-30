/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingsRepository

/**
 * The calls the freeze window covers, built from the catalog and the waiting files (G09-A F2, design 3.5), never from the Home
 * list's rows: the list is filtered, paged and hides a call that is not published yet. Pure: the names and times come in, and the
 * label-to-package lookup too, so the rules (one call per name, no imports, no sidecars, start from the name then the file) are tested.
 */
object FreezeWindowCalls {

    /**
     * A catalog row (its last-modified as [fallbackStartMs]) or a waiting file (the start its note holds as [noteStartMs]): the final
     * name and the times. The start is the note's, then the name's, then the file's, as the design orders them.
     */
    data class Source(val name: String, val fallbackStartMs: Long?, val noteStartMs: Long? = null)

    fun callsOf(catalog: List<Source>, waiting: List<Source>, packageOf: (String) -> String?): List<FreezeWindowJudge.Call> {
        val seen = HashSet<String>()
        return (catalog.asSequence() + waiting.asSequence())
            .filter { !RecordingCatalog.isSidecarFile(it.name) && !ImportedRecording.isImported(it.name) && seen.add(it.name) }
            .map { callOf(it, packageOf) }
            .toList()
    }

    private fun callOf(source: Source, packageOf: (String) -> String?): FreezeWindowJudge.Call {
        val parsed = RecordingsRepository.parseName(source.name)
        return FreezeWindowJudge.Call(
            name = source.name,
            startedAtMs = source.noteStartMs?.takeIf { it > 0L } ?: parsed.startedAtMillis ?: source.fallbackStartMs?.takeIf { it > 0L },
            number = parsed.number,
            incoming = when (parsed.direction) {
                com.baba.callvault.data.recordings.RecordingDirection.INCOMING -> true
                com.baba.callvault.data.recordings.RecordingDirection.OUTGOING -> false
                else -> null
            },
            voipApp = parsed.voipApp,
            voipPackage = parsed.voipApp?.let(packageOf),
        )
    }
}
