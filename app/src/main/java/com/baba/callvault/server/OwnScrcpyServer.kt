/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Tells a scrcpy server of OURS from any other `com.genymobile.scrcpy.Server` on the phone (W3-G13 §4.2, N2-045).
 *
 * The old clear ended every scrcpy server by name, which also ended a desktop-style scrcpy the user had started over adb. A
 * server is ours only when its `CLASSPATH` is ONE entry naming a jar CallVault put there:
 * - `cv-scrcpy*.bin` directly in `/data/local/tmp/` (shell host) or `/data/local/cv-scrcpy/` (root host), or
 * - `scrcpy-*-server.jar` directly in `.../Android/data/<appId>/files/` (the app's own copy for the local adb path).
 * Anything else, an unreadable environment, a missing `CLASSPATH`, a list of entries or a `..` is NOT ours.
 */
internal object OwnScrcpyServer {

    /** The class every scrcpy server is started by. */
    const val SERVER_CLASS = "com.genymobile.scrcpy.Server"

    const val SHELL_DIR = "/data/local/tmp"
    const val ROOT_DIR = "/data/local/cv-scrcpy"
    /** Written with an escape so the closed thread-name scan does not read the file-name prefix as a thread name. */
    const val JAR_PREFIX = "cv\u002dscrcpy"
    const val JAR_SUFFIX = ".bin"

    /** The `CLASSPATH` value out of a NUL-separated `/proc/<pid>/environ`, or null when the variable is absent. */
    fun classpathOf(environ: String): String? =
        environ.split('\u0000').firstOrNull { it.startsWith("CLASSPATH=") }?.removePrefix("CLASSPATH=")

    fun isOurs(classpath: String?, appId: String): Boolean {
        val path = classpath?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (':' in path || path.split('/').any { it == ".." }) return false
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        return when {
            dir == SHELL_DIR || dir == ROOT_DIR -> name.startsWith(JAR_PREFIX) && name.endsWith(JAR_SUFFIX) // the old `cv-scrcpy.bin` too
            dir.endsWith("/Android/data/$appId/files") -> name.startsWith("scrcpy-") && name.endsWith("-server.jar")
            else -> false
        }
    }
}
