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
import org.junit.Test

/** BabApps #522: the accessibility-uid list as `dumpsys media.audio_policy` prints it, and the list arithmetic. */
class A11yUidsTest {

    @Test fun malformedContinuationCannotReplacePolicy() {
        for (rows in listOf("\nUID[0]=7\nUID[1]=bad", " No UIDs present.\nUID[0]=7", "\nNo UIDs present.\nUID[0]=7")) {
            val dump = "Accessibility UIDs:$rows"
            val access = object : A11yUidAccess {
                var writes = 0
                override fun readDump() = dump
                override fun write(uids: List<Int>): Int { writes++; return 0 }
            }
            val result = A11yUidKeeper(access, { 0L }).assertList(A11yWord.SET, A11yWord.CALL_START)
            assertEquals(0, access.writes)
            assertEquals(A11yUidKeeper.Outcome.Failed(A11yWord.FAILED_UNREADABLE), result)
            assertNull(A11yUids.parse(dump))
        }
    }

    // The OnePlus 12 sample (a real accessibility app, uid 10320, and ours).
    private val op12 = "\tAccessibility UIDs: \n\t\tUID[0]=10320\n\t\tUID[1]=2000\n\tInput Method Service UID=10255"
    private val emulatorEmpty = "  Accessibility UIDs: No UIDs present.\n  Input Method Service UID=-1"
    private val emulatorEmptyNextLine = "\tAccessibility UIDs: \n\t\tNo UIDs present.\n\tInput Method Service UID=-1"

    @Test fun `the OP12 dump reads both uids in order`() {
        assertEquals(listOf(10320, 2000), A11yUids.parse(op12))
    }

    @Test fun `an empty list reads as empty, not as unreadable`() {
        assertEquals(emptyList<Int>(), A11yUids.parse(emulatorEmpty))
        assertEquals(emptyList<Int>(), A11yUids.parse(emulatorEmptyNextLine))
    }

    @Test fun `a dump with no header is unreadable`() {
        assertNull(A11yUids.parse("Inputs (3):\n  1. Port ID: 12"))
        assertNull(A11yUids.parse(""))
        assertNull(A11yUids.parse(null))
    }

    @Test fun `a header followed by nothing we know is unreadable, never empty`() {
        assertNull(A11yUids.parse("\tAccessibility UIDs: \n\tInput Method Service UID=10255"))
        assertNull(A11yUids.parse("\tAccessibility UIDs: \n\t\tsomething else\n"))
    }

    @Test fun `a torn list (index gap or repeat) is unreadable`() {
        assertNull(A11yUids.parse("\tAccessibility UIDs: \n\t\tUID[0]=10320\n\t\tUID[2]=2000\n"))
        assertNull(A11yUids.parse("\tAccessibility UIDs: \n\t\tUID[0]=10320\n\t\tUID[0]=2000\n"))
    }

    @Test fun `a list that ends the dump is read`() {
        assertEquals(listOf(7), A11yUids.parse("\tAccessibility UIDs: \n\t\tUID[0]=7"))
    }

    @Test fun `an uid that is not a number is unreadable`() {
        assertNull(A11yUids.parse("\tAccessibility UIDs: \n\t\tUID[0]=abc\n"))
    }

    @Test fun `adding keeps the others and appends ours once`() {
        assertEquals(listOf(10320, 2000), A11yUids.withUid(listOf(10320), 2000))
        assertEquals(listOf(10320, 2000), A11yUids.withUid(listOf(10320, 2000), 2000))
        assertEquals(listOf(2000), A11yUids.withUid(emptyList(), 2000))
    }

    @Test fun `removing takes only ours and keeps order`() {
        assertEquals(listOf(10320, 77), A11yUids.withoutUid(listOf(10320, 2000, 77), 2000))
        assertEquals(listOf(10320), A11yUids.withoutUid(listOf(10320), 2000))
        assertEquals(emptyList<Int>(), A11yUids.withoutUid(listOf(2000), 2000))
    }

    @Test fun `a list that holds ours`() {
        assertEquals(true, A11yUids.holds(listOf(10320, 2000), 2000))
        assertEquals(false, A11yUids.holds(listOf(10320), 2000))
    }

    @Test fun `the safelog text of a list is a bounded run of numbers`() {
        assertEquals("10320 2000", A11yUids.text(listOf(10320, 2000)))
        assertEquals("none", A11yUids.text(emptyList()))
    }
}
