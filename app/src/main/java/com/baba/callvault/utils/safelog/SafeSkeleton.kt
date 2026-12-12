/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.system.diagnostics.LineShaper
import com.baba.callvault.system.diagnostics.LineSkeleton
import com.baba.callvault.system.diagnostics.LogUid
import com.baba.callvault.system.diagnostics.ReportPackages
import com.baba.callvault.system.diagnostics.SystemLineRender
import com.baba.callvault.system.diagnostics.SystemLogFilter
import com.baba.callvault.utils.Redaction

/**
 * Foreign free text as a skeleton (BabApps #484, design W3-G12B2 §1.2 `skeleton` / `systemLine`, security M4). The
 * cleaner (Redaction, always-on target) and the shaper (LineSkeleton over the installed [Vocabulary]) are fixed here,
 * never a parameter. Control characters are stripped first. On top of LineSkeleton, a kept number has at most 6 digits
 * after a measurement key and 7 after `pid`, `uid` or `tid`; anything longer is `<num>`. A skeleton keeps known framework
 * words, not "no words": a word that survives is in the AOSP vocabulary and in none of the names lists.
 */
internal object SafeSkeleton {

    const val MAX_DIGITS = 6
    const val MAX_ID_DIGITS = 7
    private const val NOT_A_LOG_LINE = "[line withheld: not a log line]"
    private val ID_KEYS = setOf("pid", "uid", "tid")
    private val KEPT_PACKAGES = ReportPackages.kept("com.baba.callvault")

    fun stripControl(text: String): String = buildString(text.length) {
        for (c in text) if (c >= ' ' && c != '\u007f') append(c) else if (c == '\t' || c == '\n' || c == '\r') append(' ')
    }

    private fun clean(text: String): String = Redaction.clean(text, Redaction.Target.ALWAYS_ON)

    private fun shaper(words: Set<String>): LineShaper {
        val inner = LineSkeleton(words, KEPT_PACKAGES)
        return LineShaper { tag, message -> capDigits(inner.of(tag, message)) }
    }

    fun of(text: String, vocabulary: Vocabulary): String = runCatching {
        shaper(vocabulary.words).of("", clean(stripControl(text)))
    }.getOrDefault(LineSkeleton.WITHHELD)

    /**
     * One logcat line: another process's through SystemLineRender (template or skeleton); one of OURS (by uid, LogUid)
     * also as a skeleton, over the framework words plus our own template words (M9), never its raw message.
     */
    fun systemLine(raw: String, appUid: Int, ourPids: Set<Int>, vocabulary: Vocabulary): String = runCatching {
        val line = stripControl(raw)
        val parts = SystemLogFilter.partsOf(line) ?: return NOT_A_LOG_LINE
        val (ours, _) = LogUid.isOurs(parts.tag, parts.pid, parts.uid, appUid, ourPids)
        if (ours) {
            val tag = if (OUR_TAG.matches(parts.tag)) parts.tag else SystemLineRender.TAG_PLACEHOLDER
            "${parts.stamp}  ${parts.pid}  ${parts.tid} ${parts.level} $tag: " +
                shaper(vocabulary.words + Vocabulary.ours).of(parts.tag, clean(parts.message))
        } else {
            SystemLineRender(shaper(vocabulary.words), ::clean, appUid, ourPids).render(listOf(line)).lines.single()
        }
    }.getOrDefault(LineSkeleton.WITHHELD)

    /** A SYSLINE decoded from the wire: its head kept only when it has the exact shape, its message shaped again. */
    fun reshapeSystemLine(text: String, vocabulary: Vocabulary): String {
        val t = stripControl(text)
        if (t == NOT_A_LOG_LINE || t == LineSkeleton.WITHHELD) return t
        val m = HEAD.find(t) ?: return of(t, vocabulary)
        val tag = m.groupValues[1]
        if (tag != SystemLineRender.TAG_PLACEHOLDER && !OUR_TAG.matches(tag) && !SystemLogFilter.isListedTag(tag)) return of(t, vocabulary)
        return m.value + of(t.substring(m.range.last + 1), vocabulary)
    }

    private val OUR_TAG = Regex("CV:[A-Za-z0-9_]{1,40}")
    private val HEAD = Regex("""^\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}  \d{1,7}  \d{1,7} [VDIWEFS] ([^\s:]{1,64}|\[tag\]): """)

    /** Every all-digit token longer than the caps becomes `<num>` (LineSkeleton keeps up to 9). */
    fun capDigits(shape: String): String {
        val out = StringBuilder(shape.length)
        var i = 0
        while (i < shape.length) {
            val c = shape[i]
            if (c in '0'..'9' && (i == 0 || !isWordChar(shape[i - 1]))) {
                var end = i
                while (end < shape.length && shape[end] in '0'..'9') end++
                val standsAlone = end == shape.length || !isWordChar(shape[end])
                val run = end - i
                val cap = if (ID_KEYS.contains(keyBefore(shape, i))) MAX_ID_DIGITS else MAX_DIGITS
                if (standsAlone && run > cap) out.append(LineSkeleton.NUM) else out.append(shape, i, end)
                i = end
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun isWordChar(c: Char) = c.isLetterOrDigit() || c == '_'

    /** The word before `=` or `:` right in front of [at] (spaces allowed around the sign), lower-cased; else "". */
    private fun keyBefore(s: String, at: Int): String {
        var k = at - 1
        while (k >= 0 && s[k] == ' ') k--
        if (k < 0 || (s[k] != '=' && s[k] != ':')) return ""
        k--
        while (k >= 0 && s[k] == ' ') k--
        val end = k + 1
        while (k >= 0 && isWordChar(s[k])) k--
        return s.substring(k + 1, end).lowercase()
    }
}
