/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.utils.Redaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B round 1b (coordinator, the §3.9 rule for the always-on USB-off window): the phone's log lines stored with a
 * USB-debugging-off event keep their tag and text only when ours, a typed template when on SystemLogFilter's lists, and
 * otherwise become `[tag]` and a skeleton of the redacted message.
 */
class UsbOffWindowShapeTest {

    private val clean: (String) -> String = { Redaction.clean(it, Redaction.Target.EXPORT, "0123456789abcdef") }
    private val shaper = LineSkeleton(setOf("connected", "to", "device", "usb", "debugging", "disabled"), ReportPackages.kept("com.baba.callvault"))

    private val ourPids = setOf(4242)
    private fun shapeLine(line: String) = UsbOffLogWindow.shape(listOf(line), shaper, clean, 10234, ourPids).single()

    @Test
    fun anotherAppsUsbLineWithANameOrSerialBecomesASkeleton() {
        val out = shapeLine("11-04 09:31:04.500  6000  6001 I CarLinkUsb: usb connected to Dana's Car R58M123ABCD")
        assertEquals("11-04 09:31:04.500  6000  6001 I [tag]: usb connected to <word> <word> <word>", out)
        listOf("Dana", "R58M", "CarLink").forEach { assertFalse("kept '$it': $out", out.contains(it)) }
    }

    @Test
    fun anAdbdLineKeepsItsTemplate() {
        assertEquals(
            "11-04 09:31:04.500  700  701 I adbd: usb connection closed",
            shapeLine("11-04 09:31:04.500  700  701 I adbd: usb connection closed"),
        )
    }

    @Test
    fun ourLineKeepsItsRedactedText() {
        val line = "11-04 09:31:04.500  4242  4250 I CV:UsbWatch: USB debugging went off"
        assertEquals(clean(line), shapeLine(line))
    }

    /** Round 2 (S-M2, G-M3): a listed tag with no template is a skeleton, never its whole text; a CV: tag alone is not ours. */
    @Test
    fun aListedTagWithoutATemplateIsASkeletonAndACvTagNeedsOurPid() {
        val out = shapeLine("11-04 09:31:04.500  1000  1201 I ActivityManager: Start proc 812:com.bank.app/u0a99 for activity {com.bank.app/.DebugSettingsActivity}")
        listOf("bank", "DebugSettings").forEach { assertFalse("kept '$it': $out", out.contains(it)) }
        assertTrue(out, out.contains("ActivityManager: ") && out.contains("<pkg>"))
        val spoof = shapeLine("11-04 09:31:04.500  6000  6001 I CV:Fake: usb debugging went off for Dana")
        assertFalse(spoof, spoof.contains("Dana"))
    }
}
