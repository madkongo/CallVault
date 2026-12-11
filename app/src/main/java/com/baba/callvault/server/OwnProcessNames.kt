/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The exact names this app's own processes carry (W3-G13 §4.1, N2-045). A process is ours only by one of these, never by a
 * substring of its command line and never by a package prefix: another build of the app (`.instrtest`) and another app's
 * `:recorder` are different programs and are never killed or counted as ours.
 */
internal class OwnProcessNames(val appId: String) {

    /** The Shizuku-hosted recorder's process name (`ShizukuBackend` asks for the suffix `recorder`). */
    val recorderName: String = "$appId:recorder"

    /** True when [argv0] is exactly our Shizuku-hosted recorder's name. */
    fun isRecorderName(argv0: String): Boolean = argv0 == recorderName

    /** True when [argv0] is exactly the app's main process (G07-D's read of "the app is running"). */
    fun isAppMainProcess(argv0: String): Boolean = argv0 == appId

    /**
     * True when [path]'s PARENT directory name starts with `<appId>-`: the install directory of this package
     * (`/data/app/~~x==/com.baba.callvault-y==/base.apk`). The component is read as a whole name, never as a substring
     * anywhere on the path, so `/x/foo-com.baba.callvault-/base.apk` and `/x/com.baba.callvault.instrtest-y/base.apk` are not ours.
     */
    fun isOwnApkPath(path: String): Boolean {
        val dir = path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() } ?: return false
        return dir.substringAfterLast('/').startsWith("$appId-")
    }
}
