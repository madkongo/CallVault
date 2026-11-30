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
import com.baba.callvault.data.settings.AppFilterRead
import com.baba.callvault.data.settings.ContactFilterRead
import com.baba.callvault.data.settings.FilterRead
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.services.call.ContactIgnoreRule
import com.baba.callvault.services.call.RuleInputs
import com.baba.callvault.utils.HomeRegion
import com.baba.callvault.utils.NumberMatch
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import com.baba.callvault.integrations.adb.BoundedName

/**
 * [VoipIgnoreRule] fed from the user's settings and contacts (issue #51).
 *
 * Without contacts permission only numbers can match — a name cannot be tied to a listed number — which
 * fails toward recording, never toward skipping.
 *
 * G03-A (BabApps #255, N2-032): the check runs only off the main thread, after the capture opened (or, for "Ask me",
 * before the prompt is posted), so it may build the number library and read the contacts. The contacts reads share one
 * [CONTACTS_BUDGET_MS] budget, each bounded for real: a name is looked up with the contacts name filter, never by scanning
 * every contact. TIMEOUT MEANING: that contact fact is unknown, which answers "not ignored" (record) and says so. The main-
 * thread check and its cold re-check (G03-B r2) are gone with their last caller.
 */
object VoipIgnoredCallers {

    private const val TAG = "CV:VoipIgnore"

    /** The whole contacts part of one check. */
    const val CONTACTS_BUDGET_MS = 800L

    /** The check's answer and the always-on lines it owes the call (no names, no numbers). */
    data class OffMainCheck(val ignored: Boolean, val safeLines: List<SafeLine>) {
        /** [safeLines] as text, for the tests that read them. */
        val lines: List<String> get() = safeLines.map { it.render() }
    }

    /** Off the main thread only: may build the library, load its data, read the country and the contacts (bounded). */
    fun checkOffMain(context: Context, caller: String?): OffMainCheck {
        val prefs = AppPreferences(context)
        // G09-A F1: each filter is read as one unit. One that cannot be read records the call (never skips from a list that
        // read as empty) and says so; the distribution freeze is the distributors' to read, nothing is written here.
        val raw = prefs.rawValues()
        val appFilter = AppFilterRead.read(raw)
        val incoming = ContactFilterRead.read(raw, true)
        val outgoing = ContactFilterRead.read(raw, false)
        if (appFilter !is FilterRead.Known) return OffMainCheck(false, listOf(SafeLine.of(VoipLines.IGN_FILTER_UNREADABLE)))
        if (!appFilter.value.applyContactFilters || caller.isNullOrBlank()) return OffMainCheck(false, emptyList())
        if (incoming !is FilterRead.Known || outgoing !is FilterRead.Known) return OffMainCheck(false, listOf(SafeLine.of(VoipLines.IGN_FILTER_UNREADABLE)))
        val modeIn = incoming.value.mode
        val modeOut = outgoing.value.mode
        val modes = setOf(modeIn, modeOut)
        val numbers = VoipIgnoreRule.selectedNumbers(modeIn, incoming.value.list, modeOut, outgoing.value.list)
        val canReadContacts = PermissionChecks.hasContactsPermission(context)
        val lines = ArrayList<SafeLine>()
        // N2-051, the app-call half, through G03-B's RuleInputs: a rule that cannot work records and is named, once per call.
        RuleInputs.missing(RuleInputs.Needs(contacts = IgnoreContactsMode.ALL in modes, numbers = false), canReadContacts, hasCallLog = true)
            .forEach {
                val rule = when (it) {
                    RuleInputs.Missing.CONTACTS -> VoipLines.IGN_RULE_CONTACTS_NOT_APPLIED
                    RuleInputs.Missing.CALL_LOG -> VoipLines.IGN_RULE_NUMBERS_NOT_APPLIED
                }
                lines += SafeLine.of(VoipLines.IGN_APP_CALL_PREFIX, Arg.line(SafeLine.of(rule)))
            }
        val contacts = BoundedContacts(context, enabled = canReadContacts)
        val ignored = VoipIgnoreRule.shouldIgnore(
            caller = caller,
            enabled = true,
            modes = modes,
            selectedNumbers = numbers,
            selectedNames = numbers.mapNotNull { contacts.nameForNumber(it) }.toSet(),
            isKnownNumber = { contacts.nameForNumber(it) != null },
            isKnownName = { folded -> contacts.namesMatching(caller).any { VoipIgnoreRule.foldName(it) == folded } },
            matcher = loadingMatcher(context),
        )
        if (contacts.timedOut) {
            lines += SafeLine.of(
                if (ignored) VoipLines.IGN_CONTACTS_TIMED_OUT_MATCHED else VoipLines.IGN_CONTACTS_TIMED_OUT_RECORDING,
                Arg.ms(CONTACTS_BUDGET_MS),
            )
        }
        if (ignored) AppLogger.i(TAG, "The app call's caller is on the ignore list")
        return OffMainCheck(ignored, lines)
    }

    /** #192, off the main thread: the asset-loaded library and the home region read now; a failure is UNSURE. */
    private fun loadingMatcher(context: Context): ContactIgnoreRule.Matcher {
        val manager = runCatching { PhoneNumberManager.getInstance(context) }.getOrNull()
        val util = manager?.let { runCatching { it.phoneUtil }.getOrNull() }
        val region = manager?.let { runCatching { it.homeRegion() }.getOrNull() } ?: HomeRegion(null, HomeRegion.Source.NONE)
        return ContactIgnoreRule.Matcher { listed, caller -> NumberMatch.match(util, listed, caller, region) }
    }

    /**
     * Contacts reads for one check, all within [CONTACTS_BUDGET_MS]. A read that does not finish in what is left of the budget,
     * or any read after it ran out, answers "nothing" and marks [timedOut]. Nothing is read without the permission.
     */
    private class BoundedContacts(private val context: Context, private val enabled: Boolean) {
        private val deadline = android.os.SystemClock.elapsedRealtime() + CONTACTS_BUDGET_MS
        var timedOut = false
            private set

        fun nameForNumber(number: String): String? = read(BoundedName.VOIP_IGNORE_CONTACTS) {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }

        /** The saved names the contacts provider's own name filter returns for [name]: a few rows, never the whole list. */
        fun namesMatching(name: String): List<String> = read<List<String>>(BoundedName.VOIP_IGNORE_CONTACTS) {
            val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(name))
            context.contentResolver.query(uri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME), null, null, null)
                ?.use { c -> buildList { while (c.moveToNext()) c.getString(0)?.let(::add) } }
        }.orEmpty()

        private fun <T : Any> read(name: BoundedName, work: () -> T?): T? {
            if (!enabled) return null
            val left = deadline - android.os.SystemClock.elapsedRealtime()
            if (left <= 0) { timedOut = true; return null }
            return when (val r = BoundedCall.run(name, left, log = { AppLogger.d(TAG, it.render()) }, queueMs = minOf(left, QUEUE_MS), work = work)) {
                is BoundedResult.Done -> r.value
                is BoundedResult.TimedOut, is BoundedResult.Busy -> { timedOut = true; null }
                else -> null
            }
        }
    }

    /** How long a contacts read waits for an earlier one of this check to free the slot. */
    private const val QUEUE_MS = 200L
}
