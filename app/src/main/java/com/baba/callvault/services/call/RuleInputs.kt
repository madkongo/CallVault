/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.safelog.templates.SessionLines

/**
 * The phone-call rules that cannot work because a permission is missing (N2-051; G03 design note §3.3).
 *
 * A rule without its input records the call (contacts: `isSavedContact` answers false; call log: every number is
 * [NumberEvidence.Unknown]). This names it, once per call, in the always-on log, and [missing] is what G08 reads to
 * tell the user (F3-1). G03-A adds the app-call fields at its rebase; this file only grows (brief correction 3).
 */
object RuleInputs {

    /** [line] is the text; [word] is the typed template that writes it (a golden holds the two equal). */
    enum class Missing(val line: String, val word: SessionLines) {
        CONTACTS("rule ignore-contacts=ALL not applied: no contacts permission", SessionLines.RULE_INPUT_NO_CONTACTS),
        CALL_LOG("rule number rules not applied: no call-log permission", SessionLines.RULE_INPUT_NO_CALL_LOG),
    }

    /** What the user's carrier-call rules need, read from settings. */
    data class Needs(val contacts: Boolean, val numbers: Boolean)

    fun needs(prefs: AppPreferences): Needs {
        val modes = listOf(prefs.getIgnoreContactsModeIncoming(), prefs.getIgnoreContactsModeOutgoing())
        val numberRule = modes.any { it != IgnoreContactsMode.NONE } ||
            prefs.isIgnoreAnonymousIncomingEnabled() ||
            prefs.isIgnoreCrossCountryIncomingEnabled() || prefs.isIgnoreCrossCountryOutgoingEnabled()
        return Needs(contacts = IgnoreContactsMode.ALL in modes, numbers = numberRule)
    }

    /** Pure: which of [needs] cannot be met. */
    fun missing(needs: Needs, hasContacts: Boolean, hasCallLog: Boolean): Set<Missing> = buildSet {
        if (needs.contacts && !hasContacts) add(Missing.CONTACTS)
        if (needs.numbers && !hasCallLog) add(Missing.CALL_LOG)
    }

    /** For G08 and the call path: the rules that are configured but cannot be applied on this phone now. */
    fun missing(context: Context): Set<Missing> = missing(
        needs(AppPreferences(context)),
        hasContacts = PermissionChecks.hasContactsPermission(context),
        hasCallLog = PermissionChecks.hasCallLogPermission(context),
    )
}
