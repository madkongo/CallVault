/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.utils.FileNameStamp

/**
 * A recording's name with the person left out (BabApps #484, design W3-G12B2 §1.2 `recording`, security H2), closed on
 * every part: `stamp=<17 digits>`, then an extension from [EXTENSIONS] (any other prints `.ext`), then ` dir=` from a
 * closed set (`in`, `out`, `import`, `import_transcribeonly`, `voip`, and `voip-<label>` only for a label in
 * [KNOWN_CALLING_APP_LABELS], else `voip`). With no stamp: `?` plus the extension. So `Dr.Cohen` is `?.ext` and
 * `…_voip-DanaBank.ogg` is `… dir=voip`: only digits and closed words come out.
 */
object RecordingName {

    /** The audio, video and sidecar extensions a recording or its files use. */
    val EXTENSIONS = setOf("ogg", "opus", "m4a", "mp3", "wav", "aac", "amr", "3gp", "flac", "mp4", "json", "txt", "md")

    /** The fixed labels of the calling apps CallVault knows (ReportPackages.KNOWN_CALLING_APPS), as file names carry them. */
    val KNOWN_CALLING_APP_LABELS = setOf(
        "WhatsApp", "Telegram", "Signal", "Viber", "Skype", "Teams", "Zoom", "Meet", "Duo", "Messenger", "LINE", "Discord",
        "Phone", "Dialer",
    )

    private val DIRECTIONS = setOf("in", "out", "import", "import_transcribeonly", "voip")

    private val STAMP = Regex("""\d{8}_\d{6}\.\d{3}(?:[+-]|%2[Bb])\d{4}|${FileNameStamp.PAIR_PATTERN}""")
    private val MARKER = Regex("""^_(in|out|import(?:_transcribeonly)?|voip(?:-[^_\s.]+)?)(?=[_.\s-]|%20)""")
    private val EXTENSION = Regex("""\.([A-Za-z0-9]{1,5})$""")
    private val OUTPUT = Regex("""(?:stamp=\d{17}|\?)(?:\.([a-z0-9]{1,5}))?(?: dir=([A-Za-z_]{2,21}(?:-[A-Za-z]{2,12})?))?""")

    private const val STAMP_DIGITS = 17
    private const val LOCAL_STAMP_CHARS = 19
    private const val OTHER_EXTENSION = ".ext"

    fun safeName(name: String): String {
        val extension = EXTENSION.find(name)?.groupValues?.get(1)?.lowercase()?.let { if (it in EXTENSIONS) ".$it" else OTHER_EXTENSION }.orEmpty()
        val stamp = STAMP.findAll(name).firstOrNull { standsAlone(name, it.range) } ?: return "?$extension"
        val raw = stamp.value
        val local = if (raw.length > LOCAL_STAMP_CHARS && raw[8] == '_' && raw[15] == '.') raw.substring(0, LOCAL_STAMP_CHARS) else raw
        val digits = local.filter { it in '0'..'9' }.padEnd(STAMP_DIGITS, '0').take(STAMP_DIGITS)
        val marker = MARKER.find(name.substring(stamp.range.last + 1))?.groupValues?.get(1)?.let(::closedDirection)
        return "stamp=$digits$extension" + (marker?.let { " dir=$it" } ?: "")
    }

    /** A day+time pair counts only when no digit is glued to either side (CallEndLog's look-arounds, in code). */
    private fun standsAlone(name: String, range: IntRange): Boolean =
        (range.first == 0 || !name[range.first - 1].isDigit()) && (range.last + 1 >= name.length || !name[range.last + 1].isDigit())

    private fun closedDirection(marker: String): String {
        if (marker in DIRECTIONS) return marker
        val label = marker.removePrefix("voip-")
        return if (marker.startsWith("voip-") && label in KNOWN_CALLING_APP_LABELS) marker else "voip"
    }

    /** Whether [text] is something [safeName] can print (SafeWire's decode check). */
    fun isOutput(text: String): Boolean {
        val m = OUTPUT.matchEntire(text) ?: return false
        val ext = m.groups[1]?.value
        val dir = m.groups[2]?.value
        if (ext != null && ext != "ext" && ext !in EXTENSIONS) return false
        if (dir != null && (text.startsWith("?") || closedDirection(dir) != dir)) return false
        return true
    }
}
