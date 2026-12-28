/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.guards.GuardKit
import com.baba.callvault.data.PrivilegedMode
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit #11 (C72): a call start in Shizuku mode never writes the Wireless debugging switch. */
class CallStartAdbPolicyTest {

    @Test
    fun `Shizuku mode never writes Wireless debugging at a call start`() {
        assertFalse(CallStartAdbPolicy.mayWriteWirelessDebugging(PrivilegedMode.SHIZUKU))
    }

    @Test
    fun `standalone mode keeps its own switch handling`() {
        assertTrue(CallStartAdbPolicy.mayWriteWirelessDebugging(PrivilegedMode.STANDALONE))
    }

    private val engine: String = listOf(
        "src/main/java/com/baba/callvault/services/recording/AudioRecordingEngine.kt",
        "app/src/main/java/com/baba/callvault/services/recording/AudioRecordingEngine.kt",
    ).map(::File).first { it.exists() }.readText()

    @Test
    fun `the local ADB fallback at a call start asks the policy before it may write the switch`() {
        val a = engine.indexOf("falling back to local ADB recording path")
        assertTrue(a >= 0)
        val body = GuardKit.restOfBlock(engine, a)
        val asked = body.indexOf("CallStartAdbPolicy.mayWriteWirelessDebugging")
        assertTrue(asked >= 0)
        assertTrue(body.contains("AdbShell.withoutEnablingWirelessDebugging"))
        // The policy is asked before the first connect, so no path writes the switch ahead of the answer.
        assertTrue("the policy is asked after a connect", asked < body.indexOf("ensureConnected("))
    }
}
