/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.utils

import java.security.MessageDigest

/**
 * How a salted key, digest or hash reaches a log line (design W3-G12 §3.8 step 3; security R3-3, R4; brief
 * correction 2): `k:` + exactly 16 lowercase hex with at least one a-f letter, the form [Redaction] protects as a span.
 *
 * The value passed in is ALWAYS hashed again, with this install's log salt (G12-B0 r2, security R2: without the salt a
 * low-entropy value such as a MAC or a phone number could be tested offline from a report). So the output never holds
 * the input, even when a caller passes a raw value by mistake. Stable for one install. There is NO unsalted form: with
 * a blank salt (the recorder process has none) no key is produced, only `k:?`. SaltedKeyLogGuardTest keeps `render`
 * out of the recorder's sources. When a
 * hash has no letter (about 1 in 1800), it is hashed again with a counter until it has one; after [MAX_ROUNDS] (never
 * reached in practice) the last character is set to `a`, so the form holds for every input.
 *
 * The rendered key tells two values apart in a report; it is not the stored key (BssidPrivacy.key and the like keep
 * their own values), so nothing that compares keys changes.
 */
object SaltedKey {

    const val PREFIX = "k:"
    const val HEX_CHARS = 16
    private const val MAX_ROUNDS = 64
    private const val CONTEXT = "callvault-log-key"
    private const val HEX = "0123456789abcdef"

    /** What a key prints as where there is no salt: not a key, and not the value. */
    const val NO_SALT = "k:?"

    fun render(value: String, salt: String): String {
        if (salt.isBlank()) return NO_SALT
        var hex = ""
        for (round in 0 until MAX_ROUNDS) {
            hex = hexOf("$CONTEXT\u0000$salt\u0000$round\u0000$value")
            if (hex.any { it in 'a'..'f' }) return PREFIX + hex
        }
        return PREFIX + hex.dropLast(1) + "a"
    }

    private fun hexOf(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return buildString(HEX_CHARS) {
            for (i in 0 until HEX_CHARS / 2) {
                val b = digest[i].toInt() and 0xFF
                append(HEX[b ushr 4]).append(HEX[b and 0x0F])
            }
        }
    }
}
