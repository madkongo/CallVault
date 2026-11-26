/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.services.call.ContactIgnoreRule
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberDataGuard
import com.baba.callvault.utils.NumberDataWarmup
import com.baba.callvault.utils.NumberMatch
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger

/**
 * [VoipIgnoreRule] fed from the user's settings and contacts (issue #51).
 *
 * Without contacts permission only numbers can match — a name cannot be tied to a listed number — which
 * fails toward recording, never toward skipping.
 */
object VoipIgnoredCallers {

    private const val TAG = "CV:VoipIgnore"

    /**
     * The start check's answer. [cold]: a listed number could not be compared because the number data was not loaded
     * yet, so the answer is "not ignored" (UNSURE records) and the caller may run [isIgnoredLoading] off the main thread.
     */
    data class StartCheck(val ignored: Boolean, val cold: Boolean)

    /** For the main thread (G03-B r2, Kotlin M1): never builds the number library, loads its data or reads a binder. */
    fun check(context: Context, caller: String?): StartCheck {
        // r3 M2: every check asks; a flag check unless the data is cold or the cached country is stale (then IO refresh).
        NumberDataWarmup.request(context)
        return evaluate(context, caller, mayLoad = false)
    }

    /** [check] for the existing main-thread callers: a cold library is "not ignored". */
    fun isIgnored(context: Context, caller: String?): Boolean = check(context, caller).ignored

    /** Off the main thread only: may build the library, load its data and read the country. */
    fun isIgnoredLoading(context: Context, caller: String?): Boolean = evaluate(context, caller, mayLoad = true).ignored

    private fun evaluate(context: Context, caller: String?, mayLoad: Boolean): StartCheck {
        val prefs = AppPreferences(context)
        if (!prefs.isVoipApplyIgnoredContactsEnabled() || caller.isNullOrBlank()) return StartCheck(ignored = false, cold = false)
        val modeIn = prefs.getIgnoreContactsModeIncoming()
        val modeOut = prefs.getIgnoreContactsModeOutgoing()
        val numbers = VoipIgnoreRule.selectedNumbers(
            modeIn, prefs.getIgnoredContactsIncoming(), modeOut, prefs.getIgnoredContactsOutgoing(),
        )
        val canReadContacts = PermissionChecks.hasContactsPermission(context)
        var cold = false
        val ignored = VoipIgnoreRule.shouldIgnore(
            caller = caller,
            enabled = true,
            modes = setOf(modeIn, modeOut),
            selectedNumbers = numbers,
            selectedNames = if (canReadContacts) numbers.mapNotNull { nameFor(context, it) }.toSet() else emptySet(),
            isKnownNumber = { canReadContacts && nameFor(context, it) != null },
            isKnownName = { folded -> canReadContacts && allContactNames(context).any { VoipIgnoreRule.foldName(it) == folded } },
            matcher = if (mayLoad) loadingMatcher(context) else noLoadMatcher { cold = true },
        )
        if (ignored) AppLogger.i(TAG, "The app call's caller is on the ignore list")
        return StartCheck(ignored, cold)
    }

    /**
     * The main-thread matcher: only an instance that already exists ([PhoneNumberManager.peek]), only data already
     * loaded ([NumberDataGuard.withoutLoading]), and the country the warm-up read on IO ([NumberDataWarmup.cachedRegion]).
     * Anything cold is UNSURE (not ignored) and calls [onCold].
     */
    private fun noLoadMatcher(onCold: () -> Unit): ContactIgnoreRule.Matcher {
        val util = PhoneNumberManager.peek()?.phoneUtil
        val region = NumberDataWarmup.cachedRegion()
        return ContactIgnoreRule.Matcher { listed, caller ->
            if (util == null) {
                onCold()
                NumberMatch.Answer(NumberMatch.Result.UNSURE, "number match: number data not loaded yet; unsure", cold = true)
            } else {
                NumberDataGuard.withoutLoading { NumberMatch.match(util, listed, caller, region) }.also { if (it.cold) onCold() }
            }
        }
    }

    /** #192, off the main thread: the asset-loaded library and the home region read now; a failure is UNSURE. */
    private fun loadingMatcher(context: Context): ContactIgnoreRule.Matcher {
        val manager = runCatching { PhoneNumberManager.getInstance(context) }.getOrNull()
        val util = manager?.let { runCatching { it.phoneUtil }.getOrNull() }
        val region = manager?.let { runCatching { it.homeRegion() }.getOrNull() } ?: HomeRegion(null, HomeRegion.Source.NONE)
        return ContactIgnoreRule.Matcher { listed, caller -> NumberMatch.match(util, listed, caller, region) }
    }

    private fun nameFor(context: Context, number: String): String? = runCatching {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.onFailure { AppLogger.d(TAG, "Contact lookup failed: ${it.message}") }.getOrNull()

    private fun allContactNames(context: Context): List<String> = runCatching {
        context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI, arrayOf(ContactsContract.Contacts.DISPLAY_NAME), null, null, null,
        )?.use { c -> buildList { while (c.moveToNext()) c.getString(0)?.let(::add) } }.orEmpty()
    }.onFailure { AppLogger.d(TAG, "Contact list read failed: ${it.message}") }.getOrDefault(emptyList())
}
