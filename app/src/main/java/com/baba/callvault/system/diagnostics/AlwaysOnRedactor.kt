/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.utils.Redaction

/**
 * One place that cleans a line before it reaches an always-on file (CallEndLog, TransportTimeline, UsbDebuggingEvents,
 * SetupJournal). Those files end up in reports people attach to public issues, so nothing private may be in them.
 *
 * Since G12-B0 (BabApps #442) this is [Redaction.clean] with the always-on target: it normalises the line first (every
 * digit form, bidi and zero-width marks, every space and dash), removes numbers, long ids, MAC addresses, LAN host names
 * and addresses, storage paths to the end of their segment, e-mail addresses, API keys and every content:// or
 * file:// address, and removes a contact name (there is no salt here). It FAILS CLOSED: any error withholds the line
 * with its known keys only. A contact name written on its own, with no file name around it, cannot be found by
 * pattern: the call sites must not pass one (AlwaysOnLogScanGuardTest scans for that).
 */
object AlwaysOnRedactor {

    /** What a content or file address becomes. */
    const val URI_PLACEHOLDER = "[URI]"

    /** [line] with every private value above taken out. Never throws; on any error the line is withheld, not passed. */
    fun clean(line: String): String = Redaction.clean(line, Redaction.Target.ALWAYS_ON)
}
