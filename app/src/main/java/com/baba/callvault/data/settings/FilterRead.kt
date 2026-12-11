/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.AppPreferences.IgnoreContactsMode

/** One filter read as ONE unit: either everything it needs is readable ([Known]) or it is [Unknown] (G09-A F1, design 3.5). */
sealed interface FilterRead<out T> {
    data class Known<T>(val value: T) : FilterRead<T>
    data object Unknown : FilterRead<Nothing>
}

/** The contact filter of one direction: its mode and the list that mode uses (empty when the mode uses none). */
data class ContactFilter(val mode: IgnoreContactsMode, val list: Set<String>)

/**
 * The contact filter of one direction, from the in-memory preferences map. A wrong-typed mode, or a SELECTED / ONLY_SELECTED
 * mode whose list cannot be read, is [FilterRead.Unknown]: the call is then recorded and distribution is frozen, never "record
 * only nobody" from a list that read as empty. Pure; no log, no I/O.
 */
object ContactFilterRead {

    fun modeKey(incoming: Boolean) = if (incoming) "ignore_contacts_mode_incoming" else "ignore_contacts_mode_outgoing"
    fun ignoredKey(incoming: Boolean) = if (incoming) "ignored_contacts_incoming" else "ignored_contacts_outgoing"
    fun recordOnlyKey(incoming: Boolean) = if (incoming) "record_only_contacts_incoming" else "record_only_contacts_outgoing"

    fun read(raw: Map<String, *>, incoming: Boolean): FilterRead<ContactFilter> {
        val mode = readMode(raw[modeKey(incoming)], raw.containsKey(modeKey(incoming))) ?: return FilterRead.Unknown
        val listKey = when (mode) {
            IgnoreContactsMode.SELECTED -> ignoredKey(incoming)
            IgnoreContactsMode.ONLY_SELECTED -> recordOnlyKey(incoming)
            else -> return FilterRead.Known(ContactFilter(mode, emptySet()))
        }
        if (!raw.containsKey(listKey)) return FilterRead.Known(ContactFilter(mode, emptySet()))
        val list = UnreadableSettings.setOrNull(listKey, raw[listKey]) ?: return FilterRead.Unknown
        return FilterRead.Known(ContactFilter(mode, list))
    }

    private fun readMode(value: Any?, stored: Boolean): IgnoreContactsMode? {
        if (!stored) return IgnoreContactsMode.NONE
        val text = value as? String ?: return null
        return IgnoreContactsMode.entries.firstOrNull { it.key == text }
    }
}

/** The app-call filter: the packages that are not recorded, and whether the contact filters also apply to app calls. */
data class AppFilter(val excludedPackages: Set<String>, val applyContactFilters: Boolean)

object AppFilterRead {

    const val PACKAGES_KEY = "voip_excluded_packages"
    const val APPLY_KEY = "voip_apply_ignored_contacts"

    fun read(raw: Map<String, *>): FilterRead<AppFilter> {
        val packages = if (raw.containsKey(PACKAGES_KEY)) {
            UnreadableSettings.setOrNull(PACKAGES_KEY, raw[PACKAGES_KEY]) ?: return FilterRead.Unknown
        } else emptySet()
        val apply = when (val v = raw[APPLY_KEY]) {
            null -> if (raw.containsKey(APPLY_KEY)) null else false
            is Boolean -> v
            "true" -> true
            "false" -> false
            else -> null
        }
        if (apply == null) {
            // An unreadable switch matters only when a contact filter would be consulted for the call.
            val consulted = listOf(true, false).any { dir ->
                when (val c = ContactFilterRead.read(raw, dir)) {
                    FilterRead.Unknown -> true
                    is FilterRead.Known -> c.value.mode != IgnoreContactsMode.NONE
                }
            }
            return if (consulted) FilterRead.Unknown else FilterRead.Known(AppFilter(packages, false))
        }
        return FilterRead.Known(AppFilter(packages, apply))
    }
}
