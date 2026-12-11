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
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.IgnoreContactsMode
import com.baba.callvault.services.call.RuleInputs.Missing
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** N2-051 carrier half (G03 §3.3): a rule whose permission is missing records the call and says so, once per call. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RuleInputsTest {

    private val both = RuleInputs.Needs(contacts = true, numbers = true)

    @Test fun `nothing is missing when both permissions are held`() =
        assertEquals(emptySet<Missing>(), RuleInputs.missing(both, hasContacts = true, hasCallLog = true))

    @Test fun `ignore-all-contacts without the contacts permission is named`() =
        assertEquals(setOf(Missing.CONTACTS), RuleInputs.missing(both, hasContacts = false, hasCallLog = true))

    @Test fun `a number rule without the call-log permission is named`() =
        assertEquals(setOf(Missing.CALL_LOG), RuleInputs.missing(both, hasContacts = true, hasCallLog = false))

    @Test fun `a permission no rule needs is not reported`() =
        assertEquals(emptySet<Missing>(), RuleInputs.missing(RuleInputs.Needs(false, false), hasContacts = false, hasCallLog = false))

    @Test fun `the lines carry no number or name`() {
        assertEquals("rule ignore-contacts=ALL not applied: no contacts permission", Missing.CONTACTS.line)
        assertEquals("rule number rules not applied: no call-log permission", Missing.CALL_LOG.line)
        // The typed template writes the same text the String constant holds (BabApps #484, D2).
        Missing.entries.forEach { assertEquals(it.line, com.baba.callvault.utils.safelog.SafeLine.of(it.word).render()) }
    }

    @Test fun `needs are read from the user's settings, and missing reads the real permissions`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = AppPreferences(app)
        prefs.setIgnoreContactsModeIncoming(IgnoreContactsMode.ALL)
        shadowOf(app).denyPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        assertEquals(setOf(Missing.CONTACTS, Missing.CALL_LOG), RuleInputs.missing(app))
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG)
        assertEquals(emptySet<Missing>(), RuleInputs.missing(app))
    }
}
