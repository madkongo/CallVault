/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.services.recording.HandoffNotUsed
import com.baba.callvault.services.recording.HandoffPolicy
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class HandoffWrapFaultTest {
    private val geo = HandoffGeometry(8192, 48000, 2, 33024)
    private val lines = mutableListOf<String>()
    private var stored: String? = null
    private fun store(os: String = "os", version: Int = 1, save: (String) -> Boolean = { stored = it; true }) =
        HandoffWrapFault(os, version, { stored }, save) { lines.add(it.render()) }

    private fun stats(bad: Long, lost: Long = 0L, total: Long = 10L): AudioHandoffNative.DrainStats {
        val b = ByteBuffer.allocateDirect(AudioHandoffNative.STATS_BYTES)
        b.asLongBuffer().apply { put(2, lost); put(7, total); put(8, bad) }
        return AudioHandoffNative.DrainStats.read(b)
    }

    private fun trial(bad: Long, count: Long = 10, remembered: Boolean = false): AudioHandoffNative.DrainStats {
        val b = ByteBuffer.allocateDirect(AudioHandoffNative.STATS_BYTES)
        b.asLongBuffer().apply {
            if (!remembered) { put(7, 5L); put(8, 5L) }
            put(9, count)
            put(10, bad)
            put(11, 1L)
        }
        return AudioHandoffNative.DrainStats.read(b)
    }

    @Test fun rememberOnlyCleanMatchingCandidate() {
        val fault = store()
        fault.report(geo, trial(0, count = 9))
        assertNull(stored)
        fault.report(geo, trial(0).copy(overrunEvents = 1))
        assertNull(stored)
        fault.report(geo, trial(1))
        assertFalse(fault.active.value)
        assertTrue(fault.prefers(geo))
        assertTrue(store().prefers(geo))
        assertFalse(store().prefers(geo.copy(cblkSize = 33028)))
        assertFalse(store("updated").prefers(geo))
        assertFalse(store(version = 2).prefers(geo))
        val refused = store(version = 2, save = { false })
        refused.report(geo, trial(0))
        assertFalse(refused.prefers(geo))
        assertTrue(lines.last().contains("write failed"))
    }

    @Test fun badCandidateOverridesRememberedOffset() {
        val fault = store()
        fault.report(geo, trial(0))
        assertTrue(fault.prefers(geo))
        fault.report(geo, trial(2, remembered = true))
        assertTrue(fault.active.value)
        assertTrue(store().active.value)
        assertFalse(store().prefers(geo))
        val other = store(version = 3)
        other.report(geo, trial(5, count = 5))
        assertTrue(other.active.value)
    }

    @Test fun onlyCurrentBuildBypassesHandoff() {
        val fault = store()
        fault.report(geo, stats(4))
        fault.report(geo, stats(8, lost = 1))
        assertFalse(fault.active.value)
        fault.report(geo, stats(5, total = 5))
        assertTrue(fault.active.value)
        assertTrue(store().active.value)
        assertFalse(store("updated").active.value)
        assertFalse(store(version = 2).active.value)
        assertEquals(3, lines.size)
        assertTrue(lines.last().contains("QUIRK"))
        assertTrue(lines.last().contains("33024"))
        assertTrue(lines.last().contains("256"))
    }

    @Test fun failedWritesNeverActivate() {
        for (save in listOf<(String) -> Boolean>({ false }, { error("full") })) {
            val fault = store(save = save)
            fault.report(geo, stats(6))
            assertFalse(fault.active.value)
            assertTrue(lines.last().contains("write failed"))
        }
    }

    @Test fun carrierAndHintAgree() {
        assertFalse(HandoffPolicy.isUsable(true, true, PrivilegedMode.SHIZUKU, wrapFault = true))
        assertEquals(HandoffNotUsed.WRAP_FAULT, HandoffPolicy.notUsedBecause(true, null, 35, false, true))
        assertNull(HandoffPolicy.notUsedBecause(false, null, 35, false, true))
    }
}
