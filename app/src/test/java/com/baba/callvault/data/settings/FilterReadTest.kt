/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A F1, design 3.5: a filter is read as ONE unit; an unreadable half makes the whole unit Unknown (records, freezes). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FilterReadTest {

    private fun contact(raw: Map<String, Any?>, incoming: Boolean = true) = ContactFilterRead.read(raw, incoming)
    private fun known(mode: IgnoreContactsMode, list: Set<String> = emptySet()) = FilterRead.Known(ContactFilter(mode, list))

    @Test
    fun `nothing stored is the default filter, known and empty`() {
        assertEquals(known(IgnoreContactsMode.NONE), contact(emptyMap()))
    }

    @Test
    fun `a readable NONE or ALL is known whatever the list holds`() {
        assertEquals(known(IgnoreContactsMode.ALL), contact(mapOf("ignore_contacts_mode_incoming" to "all", "ignored_contacts_incoming" to 5)))
        assertEquals(known(IgnoreContactsMode.NONE), contact(mapOf("ignore_contacts_mode_incoming" to "none", "record_only_contacts_incoming" to "junk")))
    }

    @Test
    fun `a selected mode with a readable list is known with that list`() {
        assertEquals(
            known(IgnoreContactsMode.SELECTED, setOf("+972501234567")),
            contact(mapOf("ignore_contacts_mode_incoming" to "selected", "ignored_contacts_incoming" to setOf("+972501234567"))),
        )
        assertEquals(
            known(IgnoreContactsMode.ONLY_SELECTED, setOf("+1", "+2")),
            contact(mapOf("ignore_contacts_mode_outgoing" to "only_selected", "record_only_contacts_outgoing" to "[\"+1\",\"+2\"]"), incoming = false),
        )
    }

    @Test
    fun `record-only with an empty list stays known, an empty list is a value`() {
        assertEquals(known(IgnoreContactsMode.ONLY_SELECTED), contact(mapOf("ignore_contacts_mode_incoming" to "only_selected", "record_only_contacts_incoming" to emptySet<String>())))
    }

    @Test
    fun `a readable mode whose list cannot be read is unknown, never an empty list`() {
        assertEquals(FilterRead.Unknown, contact(mapOf("ignore_contacts_mode_incoming" to "only_selected", "record_only_contacts_incoming" to 3)))
        assertEquals(FilterRead.Unknown, contact(mapOf("ignore_contacts_mode_incoming" to "selected", "ignored_contacts_incoming" to "{nope")))
    }

    @Test
    fun `a wrong-typed or unknown mode is unknown`() {
        assertEquals(FilterRead.Unknown, contact(mapOf("ignore_contacts_mode_incoming" to 1)))
        assertEquals(FilterRead.Unknown, contact(mapOf("ignore_contacts_mode_outgoing" to "everyone"), incoming = false))
    }

    @Test
    fun `the other direction is read on its own`() {
        val raw = mapOf("ignore_contacts_mode_incoming" to 1)
        assertEquals(FilterRead.Unknown, contact(raw, true))
        assertEquals(known(IgnoreContactsMode.NONE), contact(raw, false))
    }

    @Test
    fun `the app filter is unknown when its packages cannot be read`() {
        assertEquals(FilterRead.Unknown, AppFilterRead.read(mapOf("voip_excluded_packages" to 7)))
        assertEquals(FilterRead.Known(AppFilter(setOf("com.x"), false)), AppFilterRead.read(mapOf("voip_excluded_packages" to setOf("com.x"))))
    }

    @Test
    fun `an unreadable app switch matters only when a contact filter would be consulted`() {
        val bad = mapOf("voip_apply_ignored_contacts" to 1)
        assertEquals(FilterRead.Known(AppFilter(emptySet(), false)), AppFilterRead.read(bad))
        assertEquals(FilterRead.Unknown, AppFilterRead.read(bad + ("ignore_contacts_mode_incoming" to "all")))
        assertEquals(FilterRead.Known(AppFilter(emptySet(), true)), AppFilterRead.read(mapOf("voip_apply_ignored_contacts" to "true")))
    }
}
