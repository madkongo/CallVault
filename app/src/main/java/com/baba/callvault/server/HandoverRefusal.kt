/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The stale daemon's refusal table for `handoverToInstalled(installedApk, nonce)` (W5 G04-D2 §2.7), pure. The first failing check wins and
 * its closed code is the answer, so the app counts it and logs it without parsing text.
 */
internal object HandoverRefusal {

    enum class Code { NOT_STANDALONE, BUSY, BAD_NONCE, SAME_APK, NOT_READABLE, NOT_APP_PATH, NOT_BASE_APK, NOT_OWN_APK_PATH, NOT_PROVIDER_APK, PROVIDER_UNREADABLE, COULD_NOT_START }

    const val ANSWER_STARTED = "started"
    private const val REFUSED = "refused:"
    private val EXPAND_APP = Regex("^/mnt/expand/[^/]+/app/.+")

    fun answer(code: Code): String = REFUSED + code.name

    /** The code in a daemon's answer, or null when the answer is not a closed refusal (started, null, anything else). */
    fun codeOf(answer: String?): Code? =
        answer?.takeIf { it.startsWith(REFUSED) }?.let { a -> Code.values().firstOrNull { it.name == a.removePrefix(REFUSED) } }

    /**
     * [readable] is whether [installedApk] can be read by this process; [isOwnApkPath] is `OwnProcessNames.isOwnApkPath` (a successor from a
     * directory that is not `<appId>-...` would be NOT_OURS to every host filter, and nothing would ever end it).
     */
    fun check(
        canRespawn: Boolean, busyReason: String?, nonce: String?, installedApk: String?, ownApk: String,
        readable: Boolean, isOwnApkPath: (String) -> Boolean, providerSourceDir: String? = null,
    ): Code? = when {
        !canRespawn -> Code.NOT_STANDALONE
        busyReason != null -> Code.BUSY
        nonce == null || !NONCE_FORMAT.matches(nonce) -> Code.BAD_NONCE
        installedApk.isNullOrEmpty() || installedApk == ownApk -> Code.SAME_APK
        !readable -> Code.NOT_READABLE
        hasDotDot(installedApk) || !(installedApk.startsWith("/data/app/") || EXPAND_APP.matches(installedApk)) -> Code.NOT_APP_PATH
        !installedApk.endsWith("/base.apk") -> Code.NOT_BASE_APK
        !isOwnApkPath(installedApk) -> Code.NOT_OWN_APK_PATH
        // The APK must be the one the provider's package runs from now. A provider path that cannot be read is NOT proof: fail closed (r2 Kotlin L5).
        providerSourceDir == null -> Code.PROVIDER_UNREADABLE
        providerSourceDir != installedApk -> Code.NOT_PROVIDER_APK
        else -> null
    }

    private fun hasDotDot(path: String) = path.split('/').any { it == ".." }
}
