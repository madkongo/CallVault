/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G04-D2 r2 Kotlin H1: HO_LATE_START is read where it is set, at the real arrival, and the flag never reaches a later binder. */
class HandoverArrivalFlagTest {
    @After fun reset() { assertFalse("no arrival leaves its flag set", SideloadHandover.isArrivingByHandover()) }

    private fun arrive(isHandover: Boolean, arm: () -> Unit, busy: SuccessorArrival.RefuseWhy? = null): SuccessorArrival.Verdict =
        SuccessorArrival.handle(
            nonce = "ab".repeat(16), consume = { true }, busyReason = { busy }, killOthers = {},
            arm = { SideloadHandover.armingByHandover(isHandover, arm) }, refuse = {},
        )

    @Test fun `the flag is already set when the recorder is armed, so onDaemonReady reads it at the real arrival`() {
        var seenInArm: Boolean? = null
        val verdict = arrive(true, { seenInArm = SideloadHandover.isArrivingByHandover() })
        assertEquals(SuccessorArrival.Verdict.ACCEPTED, verdict)
        assertEquals("onDaemonReady runs inside arm and must see the flag", true, seenInArm)
    }

    @Test fun `the flag does not outlive the arrival so a later unrelated binder reads false`() {
        arrive(true, { /* onDaemonReady did not take it */ })
        assertFalse(SideloadHandover.isArrivingByHandover())
    }

    @Test fun `an arm that throws leaves no flag behind`() {
        runCatching { arrive(true, { error("arm failed") }) }
        assertFalse(SideloadHandover.isArrivingByHandover())
    }

    @Test fun `a refused arrival never sets it, and an ordinary successor never does`() {
        arrive(true, { error("not armed") }, busy = SuccessorArrival.RefuseWhy.CALL_ANSWERED)
        assertFalse(SideloadHandover.isArrivingByHandover())
        var seen: Boolean? = null
        arrive(false, { seen = SideloadHandover.isArrivingByHandover() })
        assertEquals(false, seen)
    }

    @Test fun `the provider arms through the flag and no longer sets it after the verdict`() {
        val text = listOf("app/src/main/java/com/baba/callvault/server/RecorderBinderProvider.kt", "src/main/java/com/baba/callvault/server/RecorderBinderProvider.kt")
            .map { File(it) }.first { it.exists() }.readText()
        assertTrue(text.contains("SideloadHandover.armingByHandover(isHandover)"))
        assertFalse("the flag is set around arm, never after the verdict", text.contains("SideloadHandover.noteArrivedByHandover()"))
    }
}
