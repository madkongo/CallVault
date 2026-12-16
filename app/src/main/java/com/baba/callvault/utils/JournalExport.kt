/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

/** These journals have no generation stamp. Even a payload starting with r2 is untrusted. */
internal object JournalExport {
    private val setupMarker = Regex(
        """=== (?:CallVault setup journal — (?:first run, always on|restarted after the log was deleted)|""" +
            """(?:journal full; setup was still not finished at this point|a recorder connected; setup finished) \[journal-end]|""" +
            """setup needed again \((?:the (?:Disclaimer|Permissions|Wizard)|a setup) screen is showing\); journal reopened) ==="""
    )

    fun clean(text: String): String = AppLogger.entriesOf(text.lines()).joinToString("\n") { entry ->
        // A trim can leave only the end of an exception before the first complete timestamp.
        val stamped = AppLogger.ENTRY_START.containsMatchIn(entry)
        val cleaned = if (stamped) AppLogger.redact(entry, strict = true) else RedactionLogLines.MESSAGE_PLACEHOLDER
        if ("===" !in entry) cleaned else {
            // Keep only known, fixed setup markers even when they follow a message or a truncated head.
            val lines = cleaned.lines()
            entry.lines().mapIndexed { index, line ->
                if (setupMarker.matches(line)) line else lines.getOrNull(index) ?: RedactionLogLines.MESSAGE_PLACEHOLDER
            }.joinToString("\n")
        }
    }
}
