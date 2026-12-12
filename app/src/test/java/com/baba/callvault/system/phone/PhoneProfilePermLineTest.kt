/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.phone

import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.utils.safelog.LogSalt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G08-A1 (design W3-G08 §2.7): the profile line carries the three permissions, the reader asks the platform, and Q77 (CALL_LOSS) is the
 * lost Phone permission with phone-call recording on. An unknown fact never activates a rule.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneProfilePermLineTest {

    @Before fun salt() { LogSalt.resetForTest(); LogSalt.install("0123456789abcdef0123") }
    @After fun unsalt() = LogSalt.resetForTest()

    private val base = PhoneProfile.UNKNOWN.copy(phoneCallsOn = Tri.YES)

    @Test fun `the line names the three permissions`() {
        val p = base.copy(phonePerm = Tri.NO, callLogPerm = Tri.YES, contactsPerm = Tri.UNKNOWN)
        assertTrue(p.logLine(), p.logLine().endsWith("perm=phone:no,calllog:yes,contacts:?"))
        assertTrue(p.safeLine().render(), p.safeLine().render().endsWith("perm=phone:NO,calllog:YES,contacts:UNKNOWN"))
    }

    @Test fun `a permission change changes the profile id so the change line is written`() {
        assertFalse(base.copy(phonePerm = Tri.YES).hash() == base.copy(phonePerm = Tri.NO).hash())
    }

    @Test fun `Q77 applies on a proven denial with phone calls on`() {
        assertEquals(listOf("Q77"), PhoneRules.evaluate(base.copy(phonePerm = Tri.NO)).map { it.id })
        assertEquals(Severity.CALL_LOSS, PhoneRules.entries.first { it.id == "Q77" }.severity)
    }

    @Test fun `Q77 never applies on an unknown or granted permission or with phone calls off`() {
        assertTrue(PhoneRules.evaluate(base.copy(phonePerm = Tri.UNKNOWN)).none { it.id == "Q77" })
        assertTrue(PhoneRules.evaluate(base.copy(phonePerm = Tri.YES)).none { it.id == "Q77" })
        assertTrue(PhoneRules.evaluate(base.copy(phoneCallsOn = Tri.NO, phonePerm = Tri.NO)).none { it.id == "Q77" })
        assertTrue(PhoneRules.evaluate(base.copy(phoneCallsOn = Tri.UNKNOWN, phonePerm = Tri.NO)).none { it.id == "Q77" })
    }

    @Test fun `the rule change line names Q77 as a closed word`() {
        val lines = PhoneProfileReport.changeLines("old", emptySet(), base.copy(phonePerm = Tri.NO)).map { it.render() }
        assertTrue(lines.toString(), lines.any { it.startsWith("rules: Q77 on changedAt=") })
    }

    @Test fun `the reader asks the platform for each permission`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val app = shadowOf(context)
        app.grantPermissions(Manifest.permission.READ_CALL_LOG)
        app.denyPermissions(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CONTACTS)
        val p = PhoneProfileReader.read(context)
        assertEquals(Tri.NO, p.phonePerm)
        assertEquals(Tri.YES, p.callLogPerm)
        assertEquals(Tri.NO, p.contactsPerm)
    }
}
