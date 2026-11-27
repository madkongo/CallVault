/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.RedactionChars.isAsciiDigit

/**
 * The fixed-width times [RedactionSpans] protects: a recording's 17-digit stamp, our own line stamp and a logcat
 * header. Each is validated as a real date and time, so the digits of a protected span cannot carry an arbitrary number.
 */
internal object RecordingStamp {

    private const val YEAR_MIN = 2020
    private const val YEAR_MAX = 2100
    private const val OUR_STAMP_YEAR_MIN = 1970 // a phone whose clock was reset still writes its stamp
    private const val HOURS = 23
    private const val MINUTES = 59
    private const val MONTHS = 12

    /** `yyyyMMddHHmmssSSS` at [at] (17 ASCII digits already checked by the caller): a real date in 2020-2100 and a real time. */
    fun isValid(text: String, at: Int): Boolean {
        val year = number(text, at, 4)
        val month = number(text, at + 4, 2)
        val day = number(text, at + 6, 2)
        return year in YEAR_MIN..YEAR_MAX && isDate(year, month, day) &&
            number(text, at + 8, 2) <= HOURS && number(text, at + 10, 2) <= MINUTES && number(text, at + 12, 2) <= MINUTES
    }

    /** The end of `yyyy-MM-dd HH:mm:ss.SSS` at the start of [text] (our own line stamp), or 0. */
    fun ourStampEnd(text: String): Int {
        if (!shape(text, 0, "dddd-dd-dd dd:dd:dd.ddd")) return 0
        val year = number(text, 0, 4)
        val ok = year in OUR_STAMP_YEAR_MIN..YEAR_MAX && isDate(year, number(text, 5, 2), number(text, 8, 2)) && isTime(text, 11)
        return if (ok) OUR_STAMP_LENGTH else 0
    }

    private const val OUR_STAMP_LENGTH = 23

    /** `HH:mm:ss` at [at] is a real time. */
    fun isTime(text: String, at: Int): Boolean =
        number(text, at, 2) <= HOURS && number(text, at + 3, 2) <= MINUTES && number(text, at + 6, 2) <= MINUTES

    fun isMonthDay(month: Int, day: Int): Boolean = month in 1..MONTHS && day in 1..daysIn(month, LEAP_YEAR)

    private const val LEAP_YEAR = 2024

    private fun isDate(year: Int, month: Int, day: Int): Boolean = month in 1..MONTHS && day in 1..daysIn(month, year)

    private fun daysIn(month: Int, year: Int): Int = when (month) {
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    /** [text] at [at] has [pattern], where `d` is an ASCII digit and every other character stands for itself. */
    fun shape(text: String, at: Int, pattern: String): Boolean {
        if (at + pattern.length > text.length) return false
        for (k in pattern.indices) {
            val c = text[at + k]
            if (if (pattern[k] == 'd') !isAsciiDigit(c) else c != pattern[k]) return false
        }
        return true
    }

    /** The [length]-digit number at [at] (digits already checked). */
    fun number(text: String, at: Int, length: Int): Int {
        var n = 0
        for (k in at until at + length) n = n * 10 + (text[k] - '0')
        return n
    }
}

/** A logcat `threadtime` header at the start of a line: `MM-dd HH:mm:ss.SSS  pid  tid L `. */
internal object LogcatHeader {

    private const val MAX_ID_DIGITS = 7
    private const val PID_MAX = 4_194_304 // the kernel's pid_max ceiling
    private const val MAX_SPACES = 8
    private const val LEVELS = "VDIWEFA"

    /** The end of the header (after the level and its space), or 0 when [text] does not start with one. */
    fun end(text: String): Int {
        if (!RecordingStamp.shape(text, 0, "dd-dd dd:dd:dd.ddd")) return 0
        if (!RecordingStamp.isMonthDay(RecordingStamp.number(text, 0, 2), RecordingStamp.number(text, 3, 2))) return 0
        if (!RecordingStamp.isTime(text, 6)) return 0
        val pidEnd = id(text, spaces(text, TIME_END) ?: return 0) ?: return 0
        val tidEnd = id(text, spaces(text, pidEnd) ?: return 0) ?: return 0
        if (tidEnd + 2 >= text.length || text[tidEnd] != ' ' || text[tidEnd + 1] !in LEVELS || text[tidEnd + 2] != ' ') return 0
        return tidEnd + 3
    }

    private const val TIME_END = 18

    /** After 1-[MAX_SPACES] spaces at [at], or null. */
    private fun spaces(text: String, at: Int): Int? {
        var i = at
        while (i < text.length && text[i] == ' ' && i - at < MAX_SPACES) i++
        return if (i > at) i else null
    }

    /** After a process or thread id at [at] (1-7 digits, no leading zero, at most pid_max), or null. */
    private fun id(text: String, at: Int): Int? {
        val end = RedactionChars.digitsEnd(text, at)
        if (end == at || end - at > MAX_ID_DIGITS || text[at] == '0') return null
        return if (RecordingStamp.number(text, at, end - at) <= PID_MAX) end else null
    }
}
