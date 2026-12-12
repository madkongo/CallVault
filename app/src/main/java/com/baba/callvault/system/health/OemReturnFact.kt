/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

/**
 * What the recorder says about its own phone-kill returns (BabApps #533, review GP-M2 / Kotlin M3): the app asks for it through the
 * diagnostic dump, the same way it asks for the self-stop fact, so the card and the notification never decide "capped" or "CallVault brought
 * itself back" from the app's own count. The recorder keeps the numbers in memory (a restart starts them at zero, which [processAgeS] shows).
 */
object OemReturnFact {

    /** The recorder's day cap of phone-kill returns (`StoppedReturnPolicy.MAX_RETURNS_PER_DAY` is this number). */
    const val RETURNS_PER_DAY = 6

    /** The dump key the app asks with. */
    const val DUMP_KEY = "oem_return"

    /** The dump key the app registers the localized cap notice under (arg: title, a control character, text). */
    const val CAP_TEXT_KEY = "oem_cap_text"

    /** Return stamps in the last 24 hours, whether the recorder is at its day cap, and how long ago it last returned the app (null = never). */
    data class Fact(val returns24: Int, val capped: Boolean, val lastReturnAgeS: Long?, val processAgeS: Long)

    private const val PREFIX = "oem_return "

    fun encode(fact: Fact): String =
        "${PREFIX}returns24=${fact.returns24} capped=${if (fact.capped) 1 else 0} last_return_age_s=${fact.lastReturnAgeS ?: -1} process_age_s=${fact.processAgeS}"

    /** The fact, or null for anything that is not exactly this shape (an older recorder answers blank or "none"): unknown, never "no returns". */
    fun decode(text: String?): Fact? {
        val body = text?.trim()?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX) ?: return null
        val fields = body.split(' ').mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        val returns = fields["returns24"]?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val capped = when (fields["capped"]) { "1" -> true; "0" -> false; else -> return null }
        val last = fields["last_return_age_s"]?.toLongOrNull() ?: return null
        val age = fields["process_age_s"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Fact(returns, capped, last.takeIf { it >= 0 }, age)
    }
}
