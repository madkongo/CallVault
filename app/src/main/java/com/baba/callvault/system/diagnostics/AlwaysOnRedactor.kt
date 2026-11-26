/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.integrations.adb.TraceText
import com.baba.callvault.utils.AppLogger

/**
 * One place that cleans a line before it reaches an always-on file (CallEndLog, TransportTimeline, UsbDebuggingEvents,
 * SetupJournal). Those files end up in reports people attach to public issues, so nothing private may be in them.
 *
 * It removes phone numbers, recording and contact names that sit in a recording's file name, e-mail addresses and API
 * keys ([AppLogger.redactForReport]), LAN addresses ([TraceText.scrubHosts]) and any content:// or file:// address,
 * which names a folder and often a person. A contact name written on its own, with no file name around it, cannot be
 * found by pattern: the call sites must not pass one (AlwaysOnLogPrivacyTest scans for that).
 */
object AlwaysOnRedactor {

    /** What a content or file address becomes. */
    const val URI_PLACEHOLDER = "[URI]"

    private val URI = Regex("""(?:content|file)://[^\s"'<>)\]]+""")

    /** [line] with every private value above taken out. Never throws; a failure returns the line with only the address cut. */
    fun clean(line: String): String {
        val masked = URI.replace(line, URI_PLACEHOLDER)
        return runCatching { TraceText.scrubHosts(AppLogger.redactForReport(masked)) }.getOrDefault(masked)
    }
}
