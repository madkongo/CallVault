/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.media.AudioRecord
import com.baba.callvault.services.recording.handoff.HandoffSource
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #414: the app's decision reads the recorder's `held_captures` answer. This goes through the real
 * [RecorderServiceImpl.diagnosticDump] and the real registry, handoff holder and audit ledger, not through [HeldCapturesFact.encode].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderServiceHeldCapturesDumpTest {

    private class Cap(override val sessionId: Int) : CaptureHandle {
        override val label = "cap$sessionId"
        var released = false
        override fun isReleased() = released
        override fun isStarted() = true
        override fun stop() {}
        override fun release() { released = true }
    }

    private val service = RecorderServiceImpl("/nowhere.apk")
    private val caps = mutableListOf<Cap>()
    private val auditIds = mutableListOf<Int>()

    @After
    fun tearDown() {
        caps.forEach { it.released = true }
        StrayCaptureRegistry.shared.liveSessionIds()
        auditIds.forEach { CaptureAudit.released(it) }
        HandoffSource.setHeldRecordForTest(null)
    }

    private fun dump() = HeldCapturesFact.decode(service.diagnosticDump(HeldCapturesFact.DUMP_KEY, null))!!

    @Test
    fun it_counts_the_registry_the_held_handoff_record_and_the_audit_ledger() {
        val before = dump()
        caps += Cap(41).also { StrayCaptureRegistry.shared.register(it) }
        caps += Cap(42).also { StrayCaptureRegistry.shared.register(it) }
        auditIds += CaptureAudit.opened("test capture")
        HandoffSource.setHeldRecordForTest(mockk<AudioRecord>(relaxed = true))

        val now = dump()

        assertEquals(before.registry + 2, now.registry)
        assertEquals(true, now.handoff)
        assertEquals(before.audit + 1, now.audit)
        assertEquals(before.registry + 3, now.strayCount)
    }

    @Test
    fun a_released_capture_drops_out_of_the_answer() {
        val before = dump()
        val cap = Cap(43).also { caps += it; StrayCaptureRegistry.shared.register(it) }
        assertEquals(before.registry + 1, dump().registry)
        cap.released = true
        assertEquals(before.registry, dump().registry)
    }
}
