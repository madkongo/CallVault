/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.onboarding

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.services.call.RuleInputs

/**
 * The amber Home card for a Call log or Contacts permission that was taken away after setup (N2-075, design W3-G08 §3.3, N1), with the user's
 * "Don't ask again" kept per item in `cv_optional_perms`. Not exported: it is a per-phone nag state, so no setting-decision row.
 *
 * T12: granted + dismissed clears the dismissal (a later revoke raises the card once more); denied + not dismissed shows the card; denied +
 * dismissed and everything unreadable show nothing. A failed write leaves the card shown (the safe side).
 */
object OptionalPermissionCards {

    /** [rulesAffected]: the user's own rules need this permission (call log: number rules; contacts: "skip all contacts"), so the card says what is not applied. */
    data class Card(val item: SetupItem, val rulesAffected: Boolean)

    /** What a look decided: the cards to show and the dismissals to clear. */
    internal data class Decision(val show: List<SetupItem>, val clear: List<SetupItem>)

    /** The T12 table as a pure function. [reading] null (setup unreadable) decides nothing. */
    internal fun decide(reading: SetupItemsOff.Reading?, dismissed: (SetupItem) -> Boolean): Decision {
        if (reading == null) return Decision(emptyList(), emptyList())
        // The Phone permission is required and never dismissible, whatever the reading lists.
        val show = reading.optionalOff.filter { !it.required && !dismissed(it) }
        val clear = reading.optionalGranted.filter { !it.required && dismissed(it) }
        return Decision(show, clear)
    }

    internal interface Store {
        fun dismissed(item: SetupItem): Boolean
        /** True when the write was committed. */
        fun write(item: SetupItem, dismissed: Boolean): Boolean
    }

    private const val FILE = "cv_optional_perms"

    private class PrefsStore(context: Context) : Store {
        private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        override fun dismissed(item: SetupItem) = prefs.getBoolean(keyOf(item), false)
        override fun write(item: SetupItem, dismissed: Boolean) = prefs.edit().putBoolean(keyOf(item), dismissed).commit()
    }

    private fun keyOf(item: SetupItem) = when (item) {
        SetupItem.CALL_LOG -> "dismissed_call_log"
        SetupItem.CONTACTS -> "dismissed_contacts"
        SetupItem.PHONE -> "never_dismissible_phone" // unreachable: [decide] drops required items before any read
    }

    /** Off the main thread: the permission reads and a commit(). Never throws; unreadable shows nothing. */
    fun cards(context: Context): List<Card> =
        cards(SetupItemsOff.read(context), PrefsStore(context), ruleNeeds(context)) { SetupItemsOff.tellDismissalsUnreadable(context, it) }

    internal fun cards(
        reading: SetupItemsOff.Reading?, store: Store, needs: RuleInputs.Needs?, onStoreFailure: (Throwable) -> Unit = {},
    ): List<Card> {
        val decision = try {
            decide(reading) { store.dismissed(it) }
        } catch (e: RuntimeException) {
            onStoreFailure(e)
            return emptyList() // an unreadable store: no card (the dismissal cannot be known), nothing cleared
        }
        // A failed clear leaves the old dismissal: the card for a later revoke stays hidden once, never wrongly shown.
        decision.clear.forEach { store.write(it, false) }
        return decision.show.map { item ->
            Card(
                item,
                rulesAffected = when (item) {
                    SetupItem.CALL_LOG -> needs?.numbers == true
                    SetupItem.CONTACTS -> needs?.contacts == true
                    SetupItem.PHONE -> false
                },
            )
        }
    }

    /** The user's tap on "Don't ask again". Off the main thread. A failed write leaves the card to show again. */
    fun dismiss(context: Context, item: SetupItem): Boolean = !item.required && PrefsStore(context).write(item, true)

    private fun ruleNeeds(context: Context): RuleInputs.Needs? =
        try { RuleInputs.needs(AppPreferences(context)) } catch (e: RuntimeException) { null }
}
