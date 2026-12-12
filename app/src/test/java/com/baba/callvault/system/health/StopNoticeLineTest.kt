/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.AppStopHistory.StopNoticeKind
import com.baba.callvault.utils.safelog.LogSalt
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** BabApps #484 D2 round 2 (M3): a stop text is a closed word when we know its form; else only a salted key of its shape and its length. */
class StopNoticeLineTest {

    private val pkg = "com.baba.callvault"

    @Before
    fun salt() {
        LogSalt.resetForTest()
        LogSalt.install("0123456789abcdef0123")
    }

    @After
    fun unsalt() = LogSalt.resetForTest()

    @Test
    fun everyKnownFormIsItsClosedWord() {
        val cases = mapOf(
            "fully stop $pkg/0 by user request" to StopNoticeKind.USER_REQUEST,
            "[STOP APP] fully stop $pkg/0 by user request" to StopNoticeKind.USER_REQUEST,
            "[FORCE STOP] stop $pkg due to from pid 3887" to StopNoticeKind.FROM_PID,
            "stop $pkg due to installPackageLI" to StopNoticeKind.INSTALL_UPDATE,
            "stop $pkg due to setEnabledSetting" to StopNoticeKind.PACKAGE_CHANGE,
            "stop $pkg due to hiding pkg" to StopNoticeKind.HIDING_PKG,
            "stop $pkg due to oem cleaner 4711" to StopNoticeKind.UNKNOWN,
        )
        cases.forEach { (text, kind) -> assertEquals(text, kind, AppStopHistory.stopNoticeKind(text)) }
        assertEquals("stop notice: stop reason INSTALL_UPDATE", AppStopHistory.stopNoticeLine("stop $pkg due to installPackageLI").render())
    }

    @Test
    fun anUnknownTextIsOnlyAKeyAndALengthAndTheSameShapeGroups() {
        val a = AppStopHistory.stopNoticeLine("stop $pkg due to oem cleaner 4711 for Dana 0544557278").render()
        val b = AppStopHistory.stopNoticeLine("stop $pkg due to oem cleaner 4711 for Dana 0544557278").render()
        val other = AppStopHistory.stopNoticeLine("stop $pkg due to some other cleaner").render()
        assertEquals("the same text groups", a, b)
        assertNotEquals("a different text is told apart", a, other)
        assertTrue(a, Regex("stop notice: unrecognised stop reason key=k:[0-9a-f]{16} length=\\d{1,3}").matches(a))
        listOf("oem", "cleaner", "Dana", "0544557278", "4711", "<word>").forEach { assertFalse("$it in $a", a.contains(it)) }
    }
}
