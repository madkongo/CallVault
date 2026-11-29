/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.services.call.ContactIgnoreRule
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberMatch
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.PhoneNumberManager.Companion.normalisePhoneNumber

/** The production wiring of [FreezeWindowJudge]: the same number matcher and contact lookup the call path uses, read now. */
object FreezeWindowEnv {

    /** A manager that cannot be built leaves the library null, so every answer is UNSURE (the call would be recorded). */
    fun matcher(context: Context): ContactIgnoreRule.Matcher {
        val manager = runCatching { PhoneNumberManager.getInstance(context) }.getOrNull()
        val util = manager?.let { runCatching { it.phoneUtil }.getOrNull() }
        val region = manager?.let { runCatching { it.homeRegion() }.getOrNull() } ?: HomeRegion(null, HomeRegion.Source.NONE)
        return ContactIgnoreRule.Matcher { listed, caller -> NumberMatch.match(util, listed, caller, region) }
    }

    /** Throws when the phone cannot answer (no contacts permission, provider error): the judge then says "can't tell". */
    fun isKnownContact(context: Context): (String) -> Boolean = { number ->
        check(PermissionChecks.hasContactsPermission(context)) { "no contacts permission" }
        val lookup = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(normalisePhoneNumber(number)))
        val cursor = checkNotNull(context.contentResolver.query(lookup, arrayOf(ContactsContract.PhoneLookup._ID), null, null, null)) { "no provider" }
        cursor.use { it.moveToFirst() }
    }

    /** A list row as the judge sees it: the start falls back to the file's own time, as the design says. */
    fun callOf(item: RecordingItem): FreezeWindowJudge.Call = FreezeWindowJudge.Call(
        name = item.displayName,
        startedAtMs = item.startedAtMillis ?: item.lastModified.takeIf { it > 0L },
        number = item.number,
        incoming = when (item.direction) {
            RecordingDirection.INCOMING -> true
            RecordingDirection.OUTGOING -> false
            else -> null
        },
        voipApp = item.voipApp,
    )
}
