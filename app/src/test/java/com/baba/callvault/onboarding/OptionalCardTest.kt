/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.onboarding

import com.baba.callvault.services.call.RuleInputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** G08-B (design W3-G08 §3.3, N1, T12): the optional card, "Don't ask again", the clear on a re-grant, and the per-rule lines. */
class OptionalCardTest {

    private class FakeStore(val dismissed: MutableSet<SetupItem> = mutableSetOf(), val throwOnRead: Boolean = false) : OptionalPermissionCards.Store {
        var writes = 0
        override fun dismissed(item: SetupItem): Boolean {
            if (throwOnRead) throw IllegalStateException("unreadable")
            return item in dismissed
        }
        override fun write(item: SetupItem, dismissed: Boolean): Boolean {
            writes++
            if (dismissed) this.dismissed.add(item) else this.dismissed.remove(item)
            return true
        }
    }

    private fun reading(off: List<SetupItem> = emptyList(), granted: Set<SetupItem> = emptySet()) =
        SetupItemsOff.Reading(phoneOff = false, optionalOff = off, optionalGranted = granted)

    private val noRules = RuleInputs.Needs(contacts = false, numbers = false)

    @Test fun `a denied item that was not dismissed shows`() {
        val cards = OptionalPermissionCards.cards(reading(off = listOf(SetupItem.CALL_LOG, SetupItem.CONTACTS)), FakeStore(), noRules)
        assertEquals(listOf(SetupItem.CALL_LOG, SetupItem.CONTACTS), cards.map { it.item })
    }

    @Test fun `a denied item that was dismissed shows nothing and writes nothing`() {
        val store = FakeStore(mutableSetOf(SetupItem.CALL_LOG))
        assertTrue(OptionalPermissionCards.cards(reading(off = listOf(SetupItem.CALL_LOG)), store, noRules).isEmpty())
        assertEquals(0, store.writes)
    }

    @Test fun `a granted item clears its dismissal so a later revoke raises the card once more`() {
        val store = FakeStore(mutableSetOf(SetupItem.CONTACTS))
        assertTrue(OptionalPermissionCards.cards(reading(granted = setOf(SetupItem.CONTACTS)), store, noRules).isEmpty())
        assertTrue(store.dismissed.isEmpty())
        assertEquals(1, store.writes)
        assertEquals(1, OptionalPermissionCards.cards(reading(off = listOf(SetupItem.CONTACTS)), store, noRules).size)
    }

    @Test fun `a granted item that was never dismissed writes nothing`() {
        val store = FakeStore()
        OptionalPermissionCards.cards(reading(granted = setOf(SetupItem.CALL_LOG, SetupItem.CONTACTS)), store, noRules)
        assertEquals(0, store.writes)
    }

    @Test fun `an unreadable item or setup state shows nothing and clears nothing`() {
        val store = FakeStore(mutableSetOf(SetupItem.CALL_LOG))
        assertTrue(OptionalPermissionCards.cards(null, store, noRules).isEmpty())
        assertTrue(OptionalPermissionCards.cards(reading(), store, noRules).isEmpty())
        assertEquals(0, store.writes)
        assertTrue(SetupItem.CALL_LOG in store.dismissed)
    }

    @Test fun `an unreadable store shows nothing`() {
        assertTrue(OptionalPermissionCards.cards(reading(off = listOf(SetupItem.CALL_LOG)), FakeStore(throwOnRead = true), noRules).isEmpty())
    }

    @Test fun `the line follows the user's own rules`() {
        val rules = RuleInputs.Needs(contacts = true, numbers = true)
        val cards = OptionalPermissionCards.cards(reading(off = listOf(SetupItem.CALL_LOG, SetupItem.CONTACTS)), FakeStore(), rules)
        assertEquals(listOf(true, true), cards.map { it.rulesAffected })
        val plain = OptionalPermissionCards.cards(reading(off = listOf(SetupItem.CALL_LOG, SetupItem.CONTACTS)), FakeStore(), noRules)
        assertEquals(listOf(false, false), plain.map { it.rulesAffected })
        val unknown = OptionalPermissionCards.cards(reading(off = listOf(SetupItem.CALL_LOG)), FakeStore(), null)
        assertEquals(listOf(false), unknown.map { it.rulesAffected })
    }

    @Test fun `the Phone permission is never offered a dismissal`() {
        val cards = OptionalPermissionCards.cards(reading(off = listOf(SetupItem.PHONE)), FakeStore(), noRules)
        assertTrue(cards.isEmpty() || cards.none { it.item == SetupItem.PHONE })
    }
}
