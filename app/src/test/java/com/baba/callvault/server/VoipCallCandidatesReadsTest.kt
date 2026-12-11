/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #523 round 3 (N1): `getAudioDevice()` goes to audioserver, so it must never run in the shared capture-list read that the re-take gate
 * (100 ms), the guard read and the call-app identification use. Only the guard's own device read, for the call app's uid, may call it.
 */
class VoipCallCandidatesReadsTest {
    class Device(private val type: Int) {
        fun getType(): Int = type
        fun getAddress(): String = "back"
    }

    class Config(private val uid: Int, private val counter: IntArray, private val type: Int = 15) {
        fun getClientUid(): Int = uid
        fun getClientAudioSource(): Int = 7
        fun isClientSilenced(): Boolean = false
        fun isClientActive(): Boolean = true
        fun getAudioDevice(): Device { counter[0]++; return Device(type) }
    }

    class Service(private val configs: List<Config>) {
        fun getActiveRecordingConfigurations(): List<Config> = configs
    }

    private val counter = IntArray(1)
    private val service = Service(listOf(Config(10500, counter), Config(10500, counter), Config(10600, counter), Config(2000, counter)))

    @Test fun `the shared capture read never asks for a device, so the gate, the guard read and the identification never pay for it`() {
        val caps = VoipCallCandidatesReads.captures(service)!!
        assertEquals(4, caps.size)
        assertEquals(0, counter[0])
        assertTrue(caps.all { it.deviceType == null && it.deviceAddress == null })
    }

    @Test fun `the device is read only for the call app's own uid`() {
        val caps = VoipCallCandidatesReads.captures(service, deviceForUid = 10500)!!
        assertEquals(2, counter[0])
        assertEquals(listOf(15, 15, null, null), caps.map { it.deviceType })
        assertEquals("back", caps.first().deviceAddress)
    }

    @Test fun `no uid, no device read`() {
        VoipCallCandidatesReads.captures(service, deviceForUid = -1)
        assertEquals(0, counter[0])
    }

    @Test fun `getAudioDevice is named in one place only, never in the shared read`() {
        val src = java.io.File("src/main/java/com/baba/callvault/server/VoipCallCandidatesReads.kt").readText()
        assertEquals(1, Regex("getMethod\\(\"getAudioDevice\"\\)").findAll(src).count())
        val shared = src.substringAfter("internal fun captures(").substringBefore("/** The live recording configurations")
        assertTrue("the device read must sit behind deviceForUid", shared.contains("deviceForUid"))
        assertNull(Regex("otherCaptures[^}]*deviceForUid").find(src.substringAfter("fun otherCaptures").substringBefore("private fun reflectNow")))
    }
}
