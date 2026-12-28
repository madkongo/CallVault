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

    private val APP_ROOTS = listOf("/data/app/", "/data/app-staging/")
    private val PATH_STOPS = setOf('\'', '"', '<', '>', '(', ')', '[', ']', '|', ';', ',')
    private val LOOPBACK_HOSTS = listOf("127.0.0.1:", "localhost:", "[::1]:", "[::]:", "0.0.0.0:", "ip6-localhost:")
    private val THROWABLE_SUFFIXES = listOf("Exception", "Error", "Throwable")
    private const val MESSAGE_SEPARATOR = ": "

    /** `/data/app/~~<random>/<package>-<random>/base.apk` becomes the path placeholder, up to a space, a quote or a bracket. */
    fun apkPaths(text: String): String = APP_ROOTS.fold(text) { line, root -> cutRoot(line, root) }

    private fun cutRoot(text: String, root: String): String {
        var at = text.indexOf(root)
        if (at < 0) return text
        val edits = TextEdits(text)
        while (at >= 0) {
            val before = charBefore(text, at)
            if ((before == null || !isAsciiAlnum(before)) && at >= edits.end) {
                var end = at + root.length
                while (end < text.length && !text[end].isWhitespace() && text[end] !in PATH_STOPS) end++
                edits.replace(at, end, RedactionPaths.PATH_PLACEHOLDER)
                at = text.indexOf(root, end)
            } else {
                at = text.indexOf(root, at + 1)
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

    const val TEXT_PLACEHOLDER = "[text]"

    /**
     * What this line says after a throwable's separator (`Class: `), and whether the NEXT line continues that message (BabApps #518).
     * Three modes, one rule set for every line of an entry (a continuation line is cleaned as its first line is):
     * - [strict] (the line was written by an OLDER redactor, or its generation is unknown): the message is cut to the end of the line,
     *   and quoted spans and `{…}` dumps are cut wherever they stand;
     * - otherwise (a current line): the message is kept, with its quoted spans and `{…}` intent or bundle dumps cut, the places a
     *   free-form name or an app's own text appears in a framework message. Errno text, causes and what came after `;` stay;
     * - [continuation] (the line follows a message that went on): same, and in strict mode the whole line is the message.
     */
    fun messageRules(text: String, strict: Boolean, continuation: Boolean): String {
        val colon = throwableSeparator(text, strict)
        val nested = colon >= 0 && (!strict || isNestedThrowable(text, colon))
        if (continuation && !nested && !isFrame(text, strict)) {
            return if (strict && text.isNotBlank()) text.takeWhile { it == ' ' || it == '\t' } + MESSAGE_PLACEHOLDER else cutQuotedAndDumps(text)
        }
        if (colon < 0) return if (strict) cutQuotedAndDumps(text) else text
        val head = text.substring(0, colon + MESSAGE_SEPARATOR.length)
        val tail = text.substring(colon + MESSAGE_SEPARATOR.length)
        return if (strict) head + MESSAGE_PLACEHOLDER else head + cutQuotedAndDumps(tail)
    }

    // throwableSeparator checked the suffix. Only one class may fill the gap after the label.
    private fun isNestedThrowable(text: String, colon: Int): Boolean {
        val head = text.substring(0, colon).trimStart(' ', '\t')
        val name = when {
            head.startsWith("Caused by: ") -> head.removePrefix("Caused by: ")
            head.startsWith("Suppressed: ") -> head.removePrefix("Suppressed: ")
            else -> return false
        }
        return name.split('.').all { isIdentifier(it) && !it.first().isDigit() && '-' !in it }
    }

    /** Whether the line after [line] still belongs to a message: a throwable separator starts one, a stack frame ends it. */
    fun continuesMessage(line: String, wasInMessage: Boolean, strict: Boolean = true): Boolean =
        if (wasInMessage) !isFrame(line, strict) else throwableSeparator(line, strict) >= 0

    // Match the whole line. A message can start with "at " or "... " too.
    private fun isFrame(line: String, strict: Boolean): Boolean {
        val t = line.trimStart()
        if (t.startsWith("... ")) {
            val end = digitsEnd(t, 4)
            return !strict || (end > 4 && t.substring(end) == " more")
        }
        if (!t.startsWith("at ")) return false
        return !strict || isStackElement(t)
    }

    private fun isStackElement(t: String): Boolean {
        val open = t.indexOf('(')
        if (open <= 3 || !t.endsWith(')')) return false
        val call = t.substring(3, open).split('.')
        if (call.size < 2 || !call.dropLast(1).all(::isIdentifier)) return false
        val method = call.last()
        if (!isIdentifier(method) && method != "<init>" && method != "<clinit>") return false

        val location = t.substring(open + 1, t.lastIndex)
        if (location == "Native Method" || location == "Unknown Source") return true
        val file = location.substringBefore(':')
        if (!file.endsWith(".java") && !file.endsWith(".kt")) return false
        if (!isIdentifier(file.substringBeforeLast('.'))) return false
        return file == location || (file.length + 1 < location.length && digitsEnd(location, file.length + 1) == location.length)
    }

    private fun isIdentifier(text: String) =
        text.isNotEmpty() && text.all { isAsciiAlnum(it) || it == '_' || it == '$' || it == '-' }

    /** The index of the first `: ` that follows a throwable's class name, or -1. */
    private fun throwableSeparator(text: String, strict: Boolean): Int {
        var colon = text.indexOf(MESSAGE_SEPARATOR)
        while (colon >= 0) {
            if (endsWithThrowableName(text, colon, strict)) return colon
            colon = text.indexOf(MESSAGE_SEPARATOR, colon + 1)
        }
        return -1
    }

    /**
     * Quoted spans (`'…'` and `"…"`, opened after a non-letter and closed before a non-letter, so an apostrophe in a word is not one) and
     * `{…}` dumps become [TEXT_PLACEHOLDER]. An unclosed `{` runs to the end of the line.
     */
    fun cutQuotedAndDumps(text: String): String {
        if (text.indexOf('\'') < 0 && text.indexOf('"') < 0 && text.indexOf('{') < 0) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val end = when {
                c == '{' -> braceEnd(text, i)
                (c == '\'' || c == '"') && (i == 0 || !text[i - 1].isLetterOrDigit()) -> quoteEnd(text, i, c)
                else -> -1
            }
            if (end > i) { out.append(TEXT_PLACEHOLDER); i = end } else { out.append(c); i++ }
        }
        return out.toString()
    }

    /** One past the `}` that closes the `{` at [from], counting nesting; the end of the line when it never closes. */
    private fun braceEnd(text: String, from: Int): Int {
        var depth = 0
        for (k in from until text.length) {
            if (text[k] == '{') depth++ else if (text[k] == '}' && --depth == 0) return k + 1
        }
        return text.length
    }

    /** One past the closing [quote] of the span opened at [from]: the next [quote] not followed by a letter or digit; -1 when none. */
    private fun quoteEnd(text: String, from: Int, quote: Char): Int {
        var k = text.indexOf(quote, from + 1)
        while (k >= 0) {
            if (k + 1 >= text.length || !text[k + 1].isLetterOrDigit()) return k + 1
            k = text.indexOf(quote, k + 1)
        }
        return -1
    }

    private fun endsWithThrowableName(text: String, colon: Int, strict: Boolean): Boolean {
        var start = colon
        while (start > 0 && (isAsciiAlnum(text[start - 1]) || text[start - 1] == '.' || text[start - 1] == '_' || text[start - 1] == '$')) start--
        val name = text.substring(start, colon)
        // A class name, not a log key such as `lastError`: dotted, or starting with a capital.
        if (name.isEmpty() || !(name.contains('.') || name[0].isUpperCase())) return false
        val suffix = THROWABLE_SUFFIXES.firstOrNull { name.endsWith(it) } ?: return false
        return (strict && name == "Exception") || name.length > suffix.length // "Error: " alone is a word, "IOException: " is a class
    }
}
