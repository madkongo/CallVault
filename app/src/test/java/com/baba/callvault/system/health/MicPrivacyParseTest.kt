/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.MicPrivacy.State
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BabApps #432 / #409, ❌ NOT WORKING 2026-11-26: the format the OP9 (ColorOS, Android 14) really prints. [MicPrivacy.parse]
 * returned UNKNOWN for it and a call with the toggle off was saved SOUND although tail0=25500 of ms=38442.
 */
class MicPrivacyParseTest {

    /** The dump as the owner's OP9 printed it with Microphone access OFF (state_type=1 is blocked, 2 is not). */
    private val op9Blocked = "users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=1 last_change=… } } }"

    @Test
    fun `the real OP9 dump with state_type 1 is the toggle being off`() {
        assertEquals(State.BLOCKED, MicPrivacy.parse(op9Blocked))
    }

    @Test
    fun `the same dump with state_type 2 is the toggle being on`() {
        assertEquals(State.ALLOWED, MicPrivacy.parse(op9Blocked.replace("state_type=1", "state_type=2")))
    }

    @Test
    fun `a real timestamp in last_change reads the same`() {
        val dump = "users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=1 last_change=1764163800123 } } }"
        assertEquals(State.BLOCKED, MicPrivacy.parse(dump))
    }

    @Test
    fun `the multi-line layout reads the same`() {
        val dump = """
            SENSOR PRIVACY MANAGER STATE (dumpsys sensor_privacy)
            users={
              user_id=0
              sensors={
                sensor=1
                toggles={
                  toggle_type=1
                  state_type=1
                  last_change=1764163800123
                }
              }
            }
        """.trimIndent()
        assertEquals(State.BLOCKED, MicPrivacy.parse(dump))
        assertEquals(State.ALLOWED, MicPrivacy.parse(dump.replace("state_type=1", "state_type=2")))
    }

    @Test
    fun `a hardware toggle that blocks counts, though the software toggle allows`() {
        val dump = "users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=2 last_change=5 } " +
            "toggles={ toggle_type=2 state_type=1 last_change=6 } } }"
        assertEquals(State.BLOCKED, MicPrivacy.parse(dump))
    }

    @Test
    fun `every toggle allowing is allowed`() {
        val dump = "users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=2 } toggles={ toggle_type=2 state_type=2 } } }"
        assertEquals(State.ALLOWED, MicPrivacy.parse(dump))
    }

    @Test
    fun `a blocked camera cannot lend its answer to an allowed microphone`() {
        val dump = "users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=2 last_change=1 } } " +
            "sensors={ sensor=2 toggles={ toggle_type=1 state_type=1 last_change=2 } } }"
        assertEquals(State.ALLOWED, MicPrivacy.parse(dump))
    }

    @Test
    fun `a blocked microphone is found after an allowed camera block`() {
        val dump = "users={ user_id=0 sensors={ sensor=2 toggles={ toggle_type=1 state_type=2 } } " +
            "sensors={ sensor=1 toggles={ toggle_type=1 state_type=1 } } }"
        assertEquals(State.BLOCKED, MicPrivacy.parse(dump))
    }

    @Test
    fun `a sensor block with no readable toggle is unknown, never blocked`() {
        assertEquals(State.UNKNOWN, MicPrivacy.parse("users={ user_id=0 sensors={ sensor=1 toggles={ } } }"))
        assertEquals(State.UNKNOWN, MicPrivacy.parse("users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=7 } } }"))
    }

    @Test
    fun `the older enabled forms still read`() {
        assertEquals(State.BLOCKED, MicPrivacy.parse("sensor=1 is_enabled=true"))
        assertEquals(State.ALLOWED, MicPrivacy.parse("sensor=1 is_enabled=false"))
        assertEquals(State.BLOCKED, MicPrivacy.parse("sensor: 1\nis_enabled: true"))
    }

    @Test
    fun `the named forms read, ENABLED being the numeric 1 (sensor privacy enabled = the microphone blocked)`() {
        assertEquals(State.BLOCKED, MicPrivacy.parse("sensor=microphone toggles={ toggle_type=software state_type=ENABLED }"))
        assertEquals(State.ALLOWED, MicPrivacy.parse("sensor=microphone toggles={ toggle_type=software state_type=DISABLED }"))
    }

    @Test
    fun `garbage, blank and null are unknown`() {
        assertEquals(State.UNKNOWN, MicPrivacy.parse(null))
        assertEquals(State.UNKNOWN, MicPrivacy.parse(""))
        assertEquals(State.UNKNOWN, MicPrivacy.parse("Can't find service: sensor_privacy"))
        assertEquals(State.UNKNOWN, MicPrivacy.parse("state_type=1 with no sensor around it"))
    }

    @Test
    fun `only the current user's block counts, another user's blocked microphone is not ours`() {
        val dump = "users={ user_id=10 sensors={ sensor=1 toggles={ toggle_type=1 state_type=1 } } } " +
            "users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=2 } } }"
        assertEquals(State.ALLOWED, MicPrivacy.parse(dump))
        val other = "users={ user_id=0 sensors={ sensor=1 toggles={ toggle_type=1 state_type=1 } } } " +
            "users={ user_id=10 sensors={ sensor=1 toggles={ toggle_type=1 state_type=2 } } }"
        assertEquals(State.BLOCKED, MicPrivacy.parse(other))
    }

    @Test
    fun `a dump with only a work profile user and no user 0 reads as unknown, never as the other user's answer`() {
        assertEquals(State.UNKNOWN, MicPrivacy.parse("users={ user_id=10 sensors={ sensor=1 toggles={ toggle_type=1 state_type=1 } } }"))
    }
}
