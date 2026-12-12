/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #496 (coordinator, round 1b): the alarm is lost on a reboot, a clock change and an app update, so each of those plans it again. */
class PairingReplanReceiverTest {
    @Test
    fun theFourEventsThatLoseAnAlarmAreHandledAndNothingElseIs() {
        for (a in listOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.TIME_SET", "android.intent.action.TIMEZONE_CHANGED", "android.intent.action.MY_PACKAGE_REPLACED")) {
            assertTrue(a, PairingReplanReceiver.handles(a))
        }
        for (a in listOf(null, "", "android.intent.action.PHONE_STATE", "com.baba.callvault.PAIRING_REFRESH_ALARM", "android.intent.action.LOCKED_BOOT_COMPLETED")) {
            assertFalse("$a", PairingReplanReceiver.handles(a))
        }
    }

    private fun manifestElement(): String {
        val file = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml").map(::File).first { it.exists() }
        val text = file.readText()
        val at = text.indexOf("integrations.adb.PairingReplanReceiver")
        assertTrue("the receiver is declared", at >= 0)
        val start = text.lastIndexOf("<receiver", at)
        return text.substring(start, text.indexOf("</receiver>", at))
    }

    @Test
    fun theManifestDeclaresItNotExportedForExactlyThoseFourActions() {
        val el = manifestElement()
        assertTrue(el.contains("android:exported=\"false\""))
        val actions = Regex("android:name=\"(android\\.intent\\.action\\.[A-Z_]+)\"").findAll(el).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.TIME_SET", "android.intent.action.TIMEZONE_CHANGED", "android.intent.action.MY_PACKAGE_REPLACED"),
            actions,
        )
    }
}
