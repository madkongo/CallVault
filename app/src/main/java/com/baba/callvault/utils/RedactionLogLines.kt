/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.RedactionChars.charBefore
import com.baba.callvault.utils.RedactionChars.digitsEnd
import com.baba.callvault.utils.RedactionChars.isAsciiAlnum

/**
 * Shapes that builds before 2.5.2 wrote into the debug log and that the export must now cut (BabApps #518, found on the
 * OP9 on 2026-12-04): an installed-APK path, a loopback address with its port, and the free text of an exception. The
 * export re-cleans every line with the current [Redaction], whichever build wrote it, so these live in the redactor
 * itself. Hand-loop scanners, O(n); a second pass changes nothing.
 */
internal object RedactionLogLines {

    const val MESSAGE_PLACEHOLDER = "[message]"
    const val PORT_PLACEHOLDER = "[port]"

    private const val APP_ROOT = "/data/app/"
    private val PATH_STOPS = setOf('\'', '"', '<', '>', '(', ')', '[', ']', '|', ';', ',')
    private val LOOPBACK_HOSTS = listOf("127.0.0.1:", "localhost:")
    private val THROWABLE_SUFFIXES = listOf("Exception", "Error", "Throwable")
    private const val MESSAGE_SEPARATOR = ": "

    /** `/data/app/~~<random>/<package>-<random>/base.apk` becomes the path placeholder, up to a space, a quote or a bracket. */
    fun apkPaths(text: String): String {
        var at = text.indexOf(APP_ROOT)
        if (at < 0) return text
        val edits = TextEdits(text)
        while (at >= 0) {
            val before = charBefore(text, at)
            if ((before == null || !isAsciiAlnum(before)) && at >= edits.end) {
                var end = at + APP_ROOT.length
                while (end < text.length && !text[end].isWhitespace() && text[end] !in PATH_STOPS) end++
                edits.replace(at, end, RedactionPaths.PATH_PLACEHOLDER)
                at = text.indexOf(APP_ROOT, end)
            } else {
                at = text.indexOf(APP_ROOT, at + 1)
            }
        }
        return edits.result()
    }

    /** `127.0.0.1:39917` keeps the address (it says "this phone") and cuts the port (it is an adb endpoint). */
    fun loopbackPorts(text: String): String {
        if (text.indexOf(':') < 0) return text
        return LOOPBACK_HOSTS.fold(text) { line, host -> cutPortsAfter(line, host) }
    }

    private fun cutPortsAfter(text: String, host: String): String {
        var at = text.indexOf(host)
        if (at < 0) return text
        val edits = TextEdits(text)
        while (at >= 0) {
            val before = charBefore(text, at)
            val digitsStart = at + host.length
            val digitsEnd = digitsEnd(text, digitsStart)
            val wordStart = before == null || !(isAsciiAlnum(before) || before == '.')
            if (wordStart && digitsEnd > digitsStart) edits.replace(digitsStart, digitsEnd, PORT_PLACEHOLDER)
            at = text.indexOf(host, digitsStart)
        }
        return edits.result()
    }

    /**
     * The text after `<Class>Exception: ` (also `Error`, `Throwable`) up to the end of the line becomes [MESSAGE_PLACEHOLDER]:
     * an exception's message holds paths, names, numbers and addresses that no pattern lists. The class name stays, so the
     * line still says what failed. A bare word "Error: " is not a class name and stays as it is.
     */
    fun exceptionMessages(text: String): String {
        var colon = text.indexOf(MESSAGE_SEPARATOR)
        while (colon >= 0) {
            if (endsWithThrowableName(text, colon)) {
                val messageStart = colon + MESSAGE_SEPARATOR.length
                return if (text.substring(messageStart) == MESSAGE_PLACEHOLDER) text else text.substring(0, messageStart) + MESSAGE_PLACEHOLDER
            }
            colon = text.indexOf(MESSAGE_SEPARATOR, colon + 1)
        }
        return text
    }

    private fun endsWithThrowableName(text: String, colon: Int): Boolean {
        var start = colon
        while (start > 0 && (isAsciiAlnum(text[start - 1]) || text[start - 1] == '.' || text[start - 1] == '_' || text[start - 1] == '$')) start--
        val name = text.substring(start, colon)
        val suffix = THROWABLE_SUFFIXES.firstOrNull { name.endsWith(it) } ?: return false
        return name.length > suffix.length // "Error: " alone is a word, "IOException: " is a class
    }
}
