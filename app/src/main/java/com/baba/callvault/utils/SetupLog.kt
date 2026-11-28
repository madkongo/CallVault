/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.baba.callvault.utils.safelog.SafeLine

/**
 * How a setup line is written once it has moved off AppLogger (BabApps #484 F0c, design W3-G12B2 §4.2): the debug log and
 * logcat get the rendered line under the tag ([AppLogger.debugOnly], which does not feed the journal), and the always-on
 * [SetupJournal] gets the same typed line through [SetupJournal.write]. So a line is journaled once, and only a [SafeLine]
 * can reach the journal this way. SJ1 and SJ2 move the setup lines here; the AppLogger feed stays until SJ2 removes it.
 */
object SetupLog {
    fun v(tag: SetupTag, line: SafeLine, t: Throwable? = null) = write('V', tag, line, t)
    fun d(tag: SetupTag, line: SafeLine, t: Throwable? = null) = write('D', tag, line, t)
    fun i(tag: SetupTag, line: SafeLine, t: Throwable? = null) = write('I', tag, line, t)
    fun w(tag: SetupTag, line: SafeLine, t: Throwable? = null) = write('W', tag, line, t)
    fun e(tag: SetupTag, line: SafeLine, t: Throwable? = null) = write('E', tag, line, t)

    private fun write(level: Char, tag: SetupTag, line: SafeLine, t: Throwable?) {
        AppLogger.debugOnly(level, tag.tag, line.render(), t)
        SetupJournal.write(tag, level, line)
    }
}
