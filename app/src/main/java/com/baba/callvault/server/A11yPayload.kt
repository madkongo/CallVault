/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The String the app passes to `reassertA11yUid` (BabApps #522, design C): `v1;<reason>[;apps=<uid>,<uid>...]`. The reason is one of a closed set; the
 * apps are the uids of the enabled accessibility services as AudioService computes them (null when the app could not say; `apps=` with nothing after it
 * means none are enabled). The recorder never trusts the text: it is length- and count-capped, and anything it does not know is "no set".
 */
internal object A11yPayload {
    const val CALL_START = "call_start"
    const val APP_OBSERVER = "app_observer"
    private const val MAX_LENGTH = 800
    private const val MAX_UIDS = 64

    data class Parsed(val reason: String, val apps: Set<Int>?)

    fun encode(reason: String, apps: Set<Int>?): String =
        "v1;$reason" + (apps?.let { ";apps=" + it.sorted().joinToString(",") } ?: "")

    fun parse(text: String?): Parsed {
        val t = text?.takeIf { it.length <= MAX_LENGTH } ?: return Parsed("unknown", null)
        val parts = t.split(';')
        if (parts.firstOrNull() != "v1") return Parsed("unknown", null)
        val reason = parts.getOrNull(1)?.takeIf { it == CALL_START || it == APP_OBSERVER } ?: "unknown"
        val raw = parts.getOrNull(2)?.takeIf { it.startsWith("apps=") }?.removePrefix("apps=") ?: return Parsed(reason, null)
        if (raw.isEmpty()) return Parsed(reason, emptySet())
        val items = raw.split(',')
        if (items.size > MAX_UIDS) return Parsed(reason, null)
        val uids = items.map { it.takeIf { n -> n.length in 1..10 }?.toIntOrNull()?.takeIf { n -> n >= 0 } ?: return Parsed(reason, null) }
        return Parsed(reason, uids.toSet())
    }
}
