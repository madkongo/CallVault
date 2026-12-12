/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * N2-019 r3 (Kotlin review MEDIUM-1): pins the LIVE decision table of [AutoRecordRules] (the function [CallSessionManager] asks for every call
 * and the unlock count asks too): every rule, the order of the checks, and the defaults for missing data. A reorder of the checks or a changed
 * default fails here, so a change made for the count cannot silently change what is recorded.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoRecordRulesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(app)
    private val listed = "+14155550101"
    private val other = "+14155550102"

    @Before fun setUp() {
        app.getSharedPreferences("callvault_prefs", 0).edit().clear().commit()
        prefs.setAutoRecordIncomingEnabled(true)
        prefs.setAutoRecordOutgoingEnabled(true)
    }

    private fun meta(number: String?, direction: RecordingDirection, crossCountry: Boolean = false) =
        RecordingMetadata(rawPhoneNumber = number, direction = direction, isEnriched = true, isCrossCountry = crossCountry)

    private fun incoming(evidence: NumberEvidence, number: String? = (evidence as? NumberEvidence.Known)?.number, crossCountry: Boolean = false) =
        AutoRecordRules(app, prefs).evaluate(meta(number, RecordingDirection.INCOMING, crossCountry), evidence)

    private fun outgoing(evidence: NumberEvidence, number: String? = (evidence as? NumberEvidence.Known)?.number, crossCountry: Boolean = false) =
        AutoRecordRules(app, prefs).evaluate(meta(number, RecordingDirection.OUTGOING, crossCountry), evidence)

    private val known get() = NumberEvidence.Known(other)
    private val unread get() = NumberEvidence.Unknown(NumberEvidence.Why.NOT_PROVEN)

    private fun assertRecords(a: AutoRecord) { assertTrue("expected record, got $a", a.record); assertEquals(null, a.ruleSkip) }
    private fun assertSkips(a: AutoRecord, rule: String?) { assertFalse("expected skip, got $a", a.record); assertEquals(rule, a.ruleSkip) }

    private fun contactsProvider(answer: () -> Cursor?) {
        val p = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = answer()
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        ShadowContentResolver.registerProviderInternal("com.android.contacts", p.apply { attachInfo(app, null) })
    }

    // ---- direction switches ----------------------------------------------------------------------------------------------------------

    @Test fun `a direction whose auto-record switch is off records nothing and names no rule, whatever the other rules say`() {
        prefs.setAutoRecordIncomingEnabled(false)
        prefs.setAutoRecordOutgoingEnabled(false)
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        assertSkips(incoming(NumberEvidence.Withheld, number = ""), null)
        assertSkips(outgoing(known), null)
    }

    @Test fun `the two directions have their own switch`() {
        prefs.setAutoRecordIncomingEnabled(false)
        assertSkips(incoming(known), null)
        assertRecords(outgoing(known))
    }

    @Test fun `with no rule set a call records, with no doubt`() {
        val a = incoming(known)
        assertRecords(a)
        assertTrue(a.doubts.isEmpty())
        assertRecords(outgoing(known))
    }

    // ---- ignore anonymous ------------------------------------------------------------------------------------------------------------

    @Test fun `a withheld number is skipped by ignore-anonymous and recorded without it`() {
        assertRecords(incoming(NumberEvidence.Withheld, number = ""))
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        assertSkips(incoming(NumberEvidence.Withheld, number = ""), AutoRecord.RULE_ANONYMOUS)
    }

    @Test fun `a number that was not read is never anonymous - it records`() {
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        assertRecords(incoming(unread, number = ""))
        assertRecords(incoming(unread, number = null))
    }

    @Test fun `ignore-anonymous is an incoming rule only`() {
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        assertRecords(outgoing(NumberEvidence.Withheld, number = ""))
    }

    // ---- ignore cross-country --------------------------------------------------------------------------------------------------------

    @Test fun `a cross-country call is skipped by the rule of its own direction only`() {
        prefs.setIgnoreCrossCountryIncomingEnabled(true)
        assertSkips(incoming(known, crossCountry = true), AutoRecord.RULE_CROSS_COUNTRY)
        assertRecords(incoming(known, crossCountry = false))
        assertRecords(outgoing(known, crossCountry = true))
        prefs.setIgnoreCrossCountryOutgoingEnabled(true)
        assertSkips(outgoing(known, crossCountry = true), AutoRecord.RULE_CROSS_COUNTRY)
    }

    @Test fun `the cross-country flag of a number that was not read is no reading - it records`() {
        prefs.setIgnoreCrossCountryIncomingEnabled(true)
        prefs.setIgnoreCrossCountryOutgoingEnabled(true)
        val a = incoming(unread, number = "", crossCountry = true)
        assertRecords(a)
        assertTrue(a.doubts.contains(RuleDoubt.NUMBER_UNREAD))
        assertRecords(outgoing(unread, number = "", crossCountry = true))
    }

    // ---- the order of the checks -----------------------------------------------------------------------------------------------------

    @Test fun `the anonymous rule is checked before the cross-country rule`() {
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        prefs.setIgnoreCrossCountryIncomingEnabled(true)
        assertSkips(incoming(NumberEvidence.Withheld, number = "", crossCountry = true), AutoRecord.RULE_ANONYMOUS)
    }

    @Test fun `the cross-country rule is checked before the contact filter`() {
        prefs.setIgnoreCrossCountryIncomingEnabled(true)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsIncoming(setOf(other))
        assertSkips(incoming(known, crossCountry = true), AutoRecord.RULE_CROSS_COUNTRY)
        prefs.setIgnoreCrossCountryOutgoingEnabled(true)
        prefs.setIgnoreContactsModeOutgoing(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsOutgoing(setOf(other))
        assertSkips(outgoing(known, crossCountry = true), AutoRecord.RULE_CROSS_COUNTRY)
    }

    @Test fun `the direction switch is checked before every rule`() {
        prefs.setAutoRecordIncomingEnabled(false)
        prefs.setIgnoreAnonymousIncomingEnabled(true)
        assertSkips(incoming(NumberEvidence.Withheld, number = ""), null)
    }

    // ---- contact filters -------------------------------------------------------------------------------------------------------------

    @Test fun `an ignored number is skipped by ignore-contacts, another number records`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsIncoming(setOf(other))
        assertSkips(incoming(known), AutoRecord.RULE_CONTACTS)
        assertRecords(incoming(NumberEvidence.Known(listed)))
        prefs.setIgnoreContactsModeOutgoing(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsOutgoing(setOf(other))
        assertSkips(outgoing(known), AutoRecord.RULE_CONTACTS)
    }

    @Test fun `record-only-selected skips everyone not on the list, a withheld number included, and records the list`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        assertSkips(incoming(known), AutoRecord.RULE_RECORD_ONLY)
        assertSkips(incoming(NumberEvidence.Withheld, number = ""), AutoRecord.RULE_RECORD_ONLY)
        assertRecords(incoming(NumberEvidence.Known(listed)))
    }

    @Test fun `record-only-selected records a number that was not read, with the doubt said`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        val a = incoming(unread, number = "")
        assertRecords(a)
        assertTrue(a.doubts.contains(RuleDoubt.NUMBER_UNREAD))
    }

    @Test fun `the number rule of the other direction is not applied`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        assertRecords(outgoing(known))
    }

    @Test fun `a contact filter that cannot be read records the call and says so`() {
        app.getSharedPreferences("callvault_prefs", 0).edit().putInt("ignore_contacts_mode_incoming", 1).commit()
        val a = incoming(known)
        assertRecords(a)
        assertTrue(a.doubts.contains(RuleDoubt.FILTER_UNREADABLE))
        assertTrue(a.lines.isNotEmpty())
    }

    // ---- ignore all saved contacts, and what the contacts provider can do -------------------------------------------------------------

    @Test fun `ignore-saved-contacts without the contacts permission records the call, with the doubt said`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        val a = incoming(known)
        assertRecords(a)
        assertTrue(a.doubts.contains(RuleDoubt.RULE_INPUT_MISSING))
    }

    @Test fun `ignore-saved-contacts skips a saved contact and records an unsaved number`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        contactsProvider { MatrixCursor(arrayOf("_id")).apply { addRow(arrayOf<Any>(1L)) } }
        assertSkips(incoming(known), AutoRecord.RULE_CONTACTS)
        contactsProvider { MatrixCursor(arrayOf("_id")) }
        val unsaved = incoming(known)
        assertRecords(unsaved)
        assertTrue(unsaved.doubts.isEmpty())
        contactsProvider { null }
        assertRecords(incoming(known))
    }

    @Test fun `a contacts provider that throws records the call, with the doubt said`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        contactsProvider { throw IllegalStateException("provider died") }
        val a = incoming(known)
        assertRecords(a)
        assertTrue(a.doubts.contains(RuleDoubt.LOOKUP_FAILED))
    }

    @Test fun `a contacts lookup that hangs is cut at its bound, the call records, and the doubt names the timeout`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        // A provider that outlives the bound, then reports its own cancellation (the shadow resolver does not carry the signal).
        contactsProvider { Thread.sleep(300); throw android.os.OperationCanceledException("cancelled") }
        val a = AutoRecordRules(app, prefs, lookupTimeoutMs = 20L).evaluate(meta(other, RecordingDirection.INCOMING), known)
        assertRecords(a)
        assertTrue(a.doubts.toString(), a.doubts.contains(RuleDoubt.LOOKUP_TIMED_OUT))
        assertFalse(a.doubts.contains(RuleDoubt.LOOKUP_FAILED))
    }

    /**
     * A contacts query that answers after [answerAfterMs] like a real provider under a cancellation signal: it stops with OperationCanceledException
     * as soon as the signal it was handed is cancelled (what ContentResolver does). One handed no signal can never be cancelled.
     */
    private fun slowQuery(answerAfterMs: Long, answer: () -> Cursor?): (Uri, android.os.CancellationSignal?) -> Cursor? = { _, signal ->
        val end = System.nanoTime() + answerAfterMs * 1_000_000L
        while (System.nanoTime() < end) {
            signal?.throwIfCanceled()
            Thread.sleep(20)
        }
        answer()
    }

    @Test fun `LIVE decision - a slow contacts provider that does answer still skips the saved contact, as before the bound existed`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        // 3 s: past the boot count's 2 s bound. The live call path builds its rules with the default (no bound), so it waits and honours the rule.
        val slow = slowQuery(3_000) { MatrixCursor(arrayOf("_id")).apply { addRow(arrayOf<Any>(1L)) } }
        // The very construction CallSessionManager uses, plus the query seam.
        val a = AutoRecordRules(app, prefs, queryContacts = slow).evaluate(meta(other, RecordingDirection.INCOMING), known)
        assertSkips(a, AutoRecord.RULE_CONTACTS)
    }

    @Test fun `BOOT judge bound - the same slow provider is cut at the bound, the call records and the timeout is said`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        val slow = slowQuery(3_000) { MatrixCursor(arrayOf("_id")).apply { addRow(arrayOf<Any>(1L)) } }
        val a = AutoRecordRules(app, prefs, lookupTimeoutMs = 100L, queryContacts = slow).evaluate(meta(other, RecordingDirection.INCOMING), known)
        assertRecords(a)
        assertTrue(a.doubts.toString(), a.doubts.contains(RuleDoubt.LOOKUP_TIMED_OUT))
    }

    @Test fun `ignore-saved-contacts never asks the provider for a withheld or an unread number`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        var asked = 0
        contactsProvider { asked++; null }
        assertRecords(incoming(NumberEvidence.Withheld, number = ""))
        assertRecords(incoming(unread, number = ""))
        assertEquals(0, asked)
    }

    // ---- the outgoing side, withheld numbers and the matcher (r4: pins that a mutation of the live table must fail) ------------------------

    @Test fun `the outgoing contact rule reads the OUTGOING mode, not the incoming one`() {
        // Incoming: ignore a list. Outgoing: record only a list. A skip of an unlisted outgoing number must carry the outgoing mode's rule word.
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsIncoming(setOf(listed))
        prefs.setIgnoreContactsModeOutgoing(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsOutgoing(setOf(listed))
        assertSkips(outgoing(known), AutoRecord.RULE_RECORD_ONLY)
        // And the other way round: outgoing ignore-list, incoming record-only.
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf(listed))
        prefs.setIgnoreContactsModeOutgoing(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsOutgoing(setOf(other))
        assertSkips(outgoing(known), AutoRecord.RULE_CONTACTS)
    }

    @Test fun `outgoing record-only-selected skips an unlisted or withheld number and records the list`() {
        prefs.setIgnoreContactsModeOutgoing(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsOutgoing(setOf(listed))
        assertSkips(outgoing(known), AutoRecord.RULE_RECORD_ONLY)
        assertSkips(outgoing(NumberEvidence.Withheld, number = ""), AutoRecord.RULE_RECORD_ONLY)
        assertRecords(outgoing(NumberEvidence.Known(listed)))
        val unreadOut = outgoing(unread, number = "")
        assertRecords(unreadOut)
        assertTrue(unreadOut.doubts.contains(RuleDoubt.NUMBER_UNREAD))
    }

    @Test fun `outgoing ignore-saved-contacts skips a saved contact, records an unsaved one, and records without the permission`() {
        prefs.setIgnoreContactsModeOutgoing(IgnoreContactsMode.ALL)
        val noPermission = outgoing(known)
        assertRecords(noPermission)
        assertTrue(noPermission.doubts.contains(RuleDoubt.RULE_INPUT_MISSING))
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        contactsProvider { MatrixCursor(arrayOf("_id")).apply { addRow(arrayOf<Any>(1L)) } }
        assertSkips(outgoing(known), AutoRecord.RULE_CONTACTS)
        contactsProvider { MatrixCursor(arrayOf("_id")) }
        assertRecords(outgoing(known))
        // The incoming mode is not the one asked: incoming stays NONE, so an incoming call from the same saved number records.
        contactsProvider { MatrixCursor(arrayOf("_id")).apply { addRow(arrayOf<Any>(1L)) } }
        assertRecords(incoming(known))
    }

    @Test fun `an outgoing filter that cannot be read records the call and says so`() {
        app.getSharedPreferences("callvault_prefs", 0).edit().putInt("ignore_contacts_mode_outgoing", 1).commit()
        val a = outgoing(known)
        assertRecords(a)
        assertTrue(a.doubts.contains(RuleDoubt.FILTER_UNREADABLE))
    }

    @Test fun `a withheld number on a cross-country call is skipped by the cross-country rule when anonymous is not ignored`() {
        prefs.setIgnoreCrossCountryIncomingEnabled(true)
        assertSkips(incoming(NumberEvidence.Withheld, number = "", crossCountry = true), AutoRecord.RULE_CROSS_COUNTRY)
        assertRecords(incoming(NumberEvidence.Withheld, number = "", crossCountry = false))
        prefs.setIgnoreCrossCountryOutgoingEnabled(true)
        assertSkips(outgoing(NumberEvidence.Withheld, number = "", crossCountry = true), AutoRecord.RULE_CROSS_COUNTRY)
    }

    @Test fun `a local number saved without its country code is unsure against a record-only list - the call records with MATCH_UNSURE`() {
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
        prefs.setRecordOnlyContactsIncoming(setOf("0501234567"))
        val a = incoming(NumberEvidence.Known("+972501234567"))
        assertRecords(a)
        assertTrue(a.doubts.toString(), a.doubts.contains(RuleDoubt.MATCH_UNSURE))
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.SELECTED)
        prefs.setIgnoredContactsIncoming(setOf("0501234567"))
        val ignoreList = incoming(NumberEvidence.Known("+972501234567"))
        assertRecords(ignoreList)
        assertTrue(ignoreList.doubts.toString(), ignoreList.doubts.contains(RuleDoubt.MATCH_UNSURE))
    }

    /** A context whose application context cannot be read, so the number library's manager cannot be built (the fallback of [AutoRecordRules.numberMatcher]). */
    private class NoApplicationContext(base: android.content.Context) : android.content.ContextWrapper(base) {
        override fun getApplicationContext(): android.content.Context? = null
    }

    @Test fun `when the number library cannot be built every listed number is unsure - the call records with MATCH_UNSURE, never skipped`() {
        com.baba.callvault.utils.PhoneNumberManager.resetForTest()
        try {
            prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ONLY_SELECTED)
            prefs.setRecordOnlyContactsIncoming(setOf(listed))
            // With the library, an unlisted number is skipped (see the record-only test above); without it, the answer is UNSURE and records.
            val a = AutoRecordRules(NoApplicationContext(app), prefs).evaluate(meta(other, RecordingDirection.INCOMING), known)
            assertRecords(a)
            assertTrue(a.doubts.toString(), a.doubts.contains(RuleDoubt.MATCH_UNSURE))
        } finally {
            com.baba.callvault.utils.PhoneNumberManager.resetForTest()
        }
    }
}
