/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.provider.CallLog
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.services.call.RuleDoubt
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * N2-019 r2 HIGH-1: a call the user's OWN rules skip is never told as "weren't recorded", whatever the process was doing before the unlock.
 * Each rule goes through the real run (the same rule function as the live call path), with the system call log holding the number.
 * A rule that cannot be checked is UNKNOWN: not told, not marked, said in the always-on log with its cause.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockRulesRunTest : BootUnlockRunBase() {
    private val listed = "+14155550101"
    private val other = "+14155550102"
    private val foreign = "+4915112345678"
    private val prefs get() = AppPreferences(app)

    private fun toldText(count: Int) = app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, count, count.toString())
    private fun skipped(n: Int) = has(SafeLine.of(WdLines.BG_RULE_SKIPPED, Arg.count(n)))
    private fun inDoubt(n: Int, why: RuleDoubt) = has(SafeLine.of(WdLines.BG_COUNTED_IN_DOUBT, Arg.count(n), Arg.code(why)))

    @Test fun `record only selected contacts - calls from other people are not told, and are marked so Home does not raise them`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        val fromListed = LogCall(boot + 10_000, number = listed)
        val fromOther = LogCall(boot + 40_000, number = other)
        logOf(fromListed, fromOther)
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(log(), skipped(1))
        assertEquals(setOf(endOf(fromListed), endOf(fromOther)), observed().toSet())
    }

    @Test fun `record only selected contacts - only calls from other people tell nothing at all`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        val calls = arrayOf(LogCall(boot + 10_000, number = other), LogCall(boot + 40_000, number = "+14155550103"), LogCall(boot + 60_000, number = foreign))
        logOf(*calls)
        run()
        assertTrue("nothing to tell: ${posted().size} posted", posted().isEmpty())
        assertTrue(log(), skipped(3))
        assertEquals(calls.map { endOf(it) }.toSet(), observed().toSet())
    }

    @Test fun `an ignored contact is not told, another caller is`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsIncoming(setOf(listed))
        logOf(LogCall(boot + 10_000, number = listed), LogCall(boot + 40_000, number = other))
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(log(), skipped(1))
    }

    @Test fun `an anonymous call is not told when anonymous callers are ignored`() {
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        logOf(LogCall(boot + 10_000, number = "", presentation = CallLog.Calls.PRESENTATION_RESTRICTED), LogCall(boot + 40_000, number = other))
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(log(), skipped(1))
    }

    @Test fun `an OEM log that stores Private or anonymous as the number is withheld, as the live path reads it`() {
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        logOf(
            LogCall(boot + 10_000, number = "Private"),
            LogCall(boot + 30_000, number = "anonymous"),
            LogCall(boot + 50_000, number = " Unknown "),
            LogCall(boot + 70_000, number = other),
        )
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(log(), skipped(3))
    }

    @Test fun `a presentation that is not allowed is withheld whatever number the log holds`() {
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        logOf(
            LogCall(boot + 10_000, number = other, presentation = CallLog.Calls.PRESENTATION_RESTRICTED),
            LogCall(boot + 30_000, number = "", presentation = CallLog.Calls.PRESENTATION_UNKNOWN),
            LogCall(boot + 50_000, number = "", presentation = CallLog.Calls.PRESENTATION_PAYPHONE),
            LogCall(boot + 70_000, number = other),
        )
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(log(), skipped(3))
    }

    @Test fun `a cross-country call is not told when cross-country calls are ignored`() {
        prefs.setIgnoreCrossCountryIncomingEnabled(true)
        logOf(LogCall(boot + 10_000, number = foreign), LogCall(boot + 40_000, number = other))
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(log(), skipped(1))
    }

    @Test fun `an outgoing cross-country call follows the outgoing rule`() {
        prefs.setIgnoreCrossCountryOutgoingEnabled(true)
        logOf(LogCall(boot + 10_000, number = foreign, type = CallLog.Calls.OUTGOING_TYPE))
        run()
        assertTrue(posted().isEmpty())
        assertTrue(log(), skipped(1))
    }

    @Test fun `a call shorter than the minimum length is not told, a longer one is`() {
        prefs.setMinDurationSeconds(60)
        logOf(LogCall(boot + 10_000, seconds = 20, number = other), LogCall(boot + 40_000, seconds = 90, number = other))
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(log(), skipped(1))
    }

    @Test fun `a call within a second or two of the minimum length is told, with the doubt said`() {
        prefs.setMinDurationSeconds(60)
        val near = LogCall(boot + 10_000, seconds = 61, number = other)
        logOf(near)
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(observed().contains(endOf(near)))
        assertTrue(log(), inDoubt(1, RuleDoubt.LENGTH_NEAR_LIMIT))
    }

    @Test fun `a number the log does not hold is told when a rule goes by the number - the live path records it`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        val noNumber = LogCall(boot + 10_000, number = "")
        logOf(noNumber)
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertTrue(observed().contains(endOf(noNumber)))
        assertTrue(log(), inDoubt(1, RuleDoubt.NUMBER_UNREAD))
    }

    @Test fun `a missing number is not a doubt when no rule goes by the number`() {
        logOf(LogCall(boot + 10_000, number = ""))
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
    }

    @Test fun `ignoring saved contacts without the contacts permission is told - the live path records every call then`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        logOf(LogCall(boot + 10_000, number = other))
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertEquals(1, observed().size)
        assertTrue(log(), inDoubt(1, RuleDoubt.RULE_INPUT_MISSING))
    }

    @Test fun `a call that matches the list is told and nothing is in doubt`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        logOf(LogCall(boot + 10_000, number = listed))
        run()
        assertEquals(toldText(1), posted().single().extras.getString("android.text"))
        assertFalse(log(), log().contains(SafeLine.of(WdLines.BG_COUNTED_IN_DOUBT, Arg.count(1), Arg.code(RuleDoubt.NUMBER_UNREAD)).render()))
    }

    @Test fun `a contacts provider that ignores the cancel is written to the always-on log with a typed line`() {
        shadowOf(app).grantPermissions(android.Manifest.permission.READ_CONTACTS)
        AppPreferences(app).setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        // The shadow resolver carries no signal, so this provider cannot hear the cancel: it answers after the 2 s bound and its 1 s grace.
        val slow = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: android.net.Uri, p: Array<out String>?, sel: String?, args: Array<out String>?, order: String?): android.database.Cursor {
                Thread.sleep(4_000)
                return android.database.MatrixCursor(arrayOf("_id"))
            }
            override fun getType(uri: android.net.Uri): String? = null
            override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
            override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("com.android.contacts", slow.apply { attachInfo(app, null) })
        logOf(LogCall(boot + 10_000, number = "+14155550102"))
        run()
        assertTrue(log(), has(SafeLine.of(WdLines.BG_LOOKUP_NOT_CANCELLED, Arg.count(2_000))))
    }
}
