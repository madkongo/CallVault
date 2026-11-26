/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

/**
 * Quotes a value for a POSIX shell command line. A value that comes from another app (a notification key, a package
 * name, a path) is data; interpolated bare it can end its quote and run something else. ShellArgumentGuardTest
 * requires every interpolation in a shell command to go through here, or to be named in its allow list.
 */
object ShellArg {
    /** [value] as one single-quoted shell word: the whole text is literal, a ' inside it becomes '\''. */
    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
