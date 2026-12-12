/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.guards.AlwaysOnLogScanGuardTest
import com.baba.callvault.guards.GuardKit
import com.baba.callvault.utils.Redaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G12-B (design W3-G12 §3.3, N2-090, security M4): the recorder writes no network name. The approval line used to read
 * `Approved Wi-Fi "<SSID>" …`, and with logging on the recorder's ring reaches every report. The scan sample that trips
 * on an SSID is in AlwaysOnLogScanGuardTest.identifierScanTripsOnAnSsidInAnyLogCall.
 */
class SsidNeverLoggedTest {

    private val source = File(GuardKit.mainRoot, "server/WirelessDebuggingApproval.kt").readText()

    /** The body of `fun approveCurrentNetwork`, by brace matching (no fixed character window). */
    private fun approveBody(): String {
        val cl = GuardKit.clean(source)
        val at = cl.masked.indexOf("fun approveCurrentNetwork(")
        assertTrue("approveCurrentNetwork not found", at >= 0)
        val open = cl.masked.indexOf('{', at)
        return cl.code.substring(open, GuardKit.matching(cl.masked, open) + 1)
    }

    @Test
    fun theApprovalLineNamesNoNetwork() {
        val body = approveBody()
        assertEquals(emptyList<Any>(), AlwaysOnLogScanGuardTest.IdentifierScanner.scan(source))
        assertFalse(body, body.contains("identity.ssid"))
        assertTrue(body, body.contains("\"Approved the current Wi-Fi network for Wireless debugging (alwaysAllow=\$alwaysAllow)\""))
        // The old comment claimed the name was "never sent anywhere"; the ring is drained into every report.
        assertFalse(source.contains("never sent anywhere"))
    }

    @Test
    fun theNewLineSurvivesTheExportRedactorUnchanged() {
        val line = "Approved the current Wi-Fi network for Wireless debugging (alwaysAllow=true)"
        assertEquals(line, Redaction.clean(line, Redaction.Target.EXPORT, "0123456789abcdef"))
        assertEquals(line, Redaction.clean(line, Redaction.Target.ALWAYS_ON))
    }
}
