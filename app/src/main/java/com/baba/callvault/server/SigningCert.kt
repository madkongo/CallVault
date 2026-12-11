/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Context
import android.content.pm.PackageManager
import java.security.MessageDigest

/**
 * The SHA-256 of this app's signing certificate (W3-G13 §3.3). The app passes it to the recorder beside the secret, so the recorder
 * delivers only to a package signed by the same key; the hash is never written to a log.
 */
object SigningCert {

    /** Lower-case hex of every signer's SHA-256 (the current signers, which stay the same on both sides of a delivery). Empty when unreadable. */
    fun hashesOf(signers: List<ByteArray>?): List<String> = signers.orEmpty().map { hex(MessageDigest.getInstance("SHA-256").digest(it)) }

    /** The app's current signing certificate hash, or null when it cannot be read (the recorder then falls back to the APK-presence rule). */
    fun ownHash(context: Context): String? = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signing = info.signingInfo ?: return@runCatching null
        hashesOf(signing.apkContentsSigners?.map { it.toByteArray() }).firstOrNull()
    }.getOrNull()

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
