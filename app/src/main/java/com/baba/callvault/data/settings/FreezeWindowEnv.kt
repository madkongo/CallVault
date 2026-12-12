/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.content.Context
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.baba.callvault.ui.common.VoipAppIcons
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.system.storage.WaitingNote
import com.baba.callvault.data.recordings.SupersededOriginals
import com.baba.callvault.data.recordings.RecordingCatalog
import android.net.Uri
import android.provider.ContactsContract
import com.baba.callvault.services.call.ContactIgnoreRule
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberMatch
import com.baba.callvault.utils.runCatchingSuspend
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

    /**
     * The calls the window can hold: the catalog (a superseded original is parked data, not a call) plus the waiting files by the
     * final name their note holds. Null when the catalog cannot be read: the card then keeps asking instead of judging by a guess.
     */
    suspend fun calls(context: Context): List<FreezeWindowJudge.Call>? = withContext(Dispatchers.IO) {
        val entries = RecordingCatalog.allOrNull(context)?.let { SupersededOriginals.withoutOrNull(context, it) { e -> e.displayName } }
            ?: return@withContext null
        val waiting = runCatchingSuspend { WaitingRecordings.files(context) }.getOrDefault(emptyList()).mapNotNull { file ->
            WaitingNote.read(file)?.note?.let { FreezeWindowCalls.Source(it.fileName, file.lastModified(), it.startedAtMillis) }
        }
        FreezeWindowCalls.callsOf(entries.map { FreezeWindowCalls.Source(it.displayName, it.lastModified) }, waiting) { label ->
            VoipAppIcons.packageFor(context, label)
        }
    }
}
