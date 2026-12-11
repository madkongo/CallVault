/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #484 SJ1 round 2: the unanswered-open line names the destination by a closed service word. */
class OpenDestinationTest {

    @Test
    fun `an open destination is named by its service word and nothing else`() {
        assertEquals(OpenDestination.SHELL, OpenDestination.of("shell:dumpsys activity | grep Dana"))
        assertEquals(OpenDestination.EXEC, OpenDestination.of("exec:cat /sdcard/Dana.m4a"))
        assertEquals(OpenDestination.TCPIP, OpenDestination.of("tcpip:5555"))
        assertEquals(OpenDestination.USB, OpenDestination.of("usb:"))
        assertEquals(OpenDestination.LOCALABSTRACT, OpenDestination.of("localabstract:scrcpy_0123abcd"))
        assertEquals(OpenDestination.SYNC, OpenDestination.of("sync:"))
        assertEquals(OpenDestination.REBOOT, OpenDestination.of("reboot:bootloader"))
        // A prefix that is not ours, no colon, empty and a case trick are all UNKNOWN, never the text.
        listOf("Dana:x", "dana", "", "SHELL:ls", "shell", "shellx:ls").forEach { assertEquals(it, OpenDestination.UNKNOWN, OpenDestination.of(it)) }
    }

    @Test
    fun `the unanswered open line names the destination and holds no command text`() {
        val line = SafeLine.of(SetupLines.OPEN_UNANSWERED_DESTINATION, Arg.code(OpenDestination.of("shell:cat /sdcard/Dana 0544557278")), Arg.ms(5000), Arg.threadName(Thread("cv-keepalive-io"))).render()
        assertEquals("adbd did not answer an open of a 'shell' destination within 5000ms — interrupting cv-keepalive-io to release the connection lock", line)
        assertFalse(line, line.contains("Dana") || line.contains("0544557278"))
        assertTrue(SafeLine.of(SetupLines.OPEN_UNANSWERED_DESTINATION, Arg.code(OpenDestination.UNKNOWN), Arg.ms(1), Arg.threadName(Thread("cv-keepalive-io"))).render().contains("'unknown' destination"))
    }
}
