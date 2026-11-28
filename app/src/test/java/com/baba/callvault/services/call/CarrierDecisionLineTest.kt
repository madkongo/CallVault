/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.system.diagnostics.AlwaysOnRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G12-A1 (design §0, §2.2, §9 CarrierDecisionLineTest): the decision line's exact shape, and `callAt=<13 digits>` surviving the
 * always-on redactor while `wall=<13 digits>` does not (the §0 rule every epoch value follows).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarrierDecisionLineTest {

    private val settings = CarrierDecision.Settings(
        master = false, calls = true, autoIn = true, autoOut = false, fromAnswer = false, minLenSeconds = 0,
        anonIn = false, crossCountryIn = false, crossCountryOut = false,
        contactsIn = IgnoreContactsMode.NONE, contactsInCount = null,
        contactsOut = IgnoreContactsMode.ONLY_SELECTED, contactsOutCount = 3,
    )

    @Test
    fun `the master-off line reads as the design's table`() {
        assertEquals(
            "phone call decision: NOT STARTED (master_off: recording is switched off in the app) dir=in callAt=1764230400123 " +
                "settings=[master=off calls=on auto=in:on,out:off fromAnswer=off minLen=0s anonIn=off xcIn=off xcOut=off " +
                "contactsIn=OFF contactsOut=ONLY_SELECTED/3]",
            CarrierDecision.line(CarrierDecision.Code.MASTER_OFF, RecordingDirection.INCOMING, 1_764_230_400_123L, settings).render(),
        )
    }

    @Test
    fun `each code's words`() {
        fun line(code: CarrierDecision.Code, rule: CarrierDecision.Rule? = null) =
            CarrierDecision.line(code, RecordingDirection.OUTGOING, 1L, settings, rule).render()
        assertTrue(line(CarrierDecision.Code.CALLS_OFF).startsWith("phone call decision: NOT STARTED (calls_off: phone-call recording is off) dir=out"))
        assertTrue(line(CarrierDecision.Code.RECORD).startsWith("phone call decision: RECORD (auto-record on for this direction) "))
        assertTrue(line(CarrierDecision.Code.RECORD_AT_ANSWER).startsWith("phone call decision: RECORD_AT_ANSWER (starts when the call is answered) "))
        assertTrue(line(CarrierDecision.Code.OFFER).startsWith("phone call decision: OFFER (auto-record off for this direction; recorded only if Record is tapped) "))
        assertTrue(
            line(CarrierDecision.Code.OFFER_QUIET, CarrierDecision.Rule.of(AutoRecord.RULE_CONTACTS))
                .startsWith("phone call decision: OFFER_QUIET (rule ignore-contacts; recorded only if Record is tapped) "),
        )
    }

    @Test
    fun `an unreadable setting or time reads as a question mark, never a guess`() {
        val unread = settings.copy(master = null, minLenSeconds = null, contactsOut = IgnoreContactsMode.SELECTED, contactsOutCount = null, contactsIn = null)
        val line = CarrierDecision.line(CarrierDecision.Code.RECORD, null, 0L, unread).render()
        assertTrue(line, line.contains("dir=? callAt=? settings=[master=? "))
        assertTrue(line, line.contains("minLen=? "))
        assertTrue(line, line.contains("contactsIn=? contactsOut=SELECTED/?]"))
    }

    @Test
    fun `callAt survives the redactor, wall does not`() {
        val at = 1_764_230_400_123L
        val cleaned = AlwaysOnRedactor.clean(CarrierDecision.line(CarrierDecision.Code.OFFER, RecordingDirection.INCOMING, at, settings).render())
        assertTrue(cleaned, cleaned.contains("callAt=$at"))
        assertFalse("the §0 rule: an epoch under another key is taken for a number", AlwaysOnRedactor.clean("wall=$at").contains("$at"))
    }

    @Test
    fun `an unknown rule is a literal, never its text`() {
        assertEquals(CarrierDecision.Rule.OTHER, CarrierDecision.Rule.of("rule from a future version"))
        assertEquals(null, CarrierDecision.Rule.of(null))
    }
}
