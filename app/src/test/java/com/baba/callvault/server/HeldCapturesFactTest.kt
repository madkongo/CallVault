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

class HeldCapturesFactTest {
    @Test
    fun the_stray_count_is_the_registry_plus_the_held_handoff_record() {
        assertEquals(0, HeldCapturesFact(0, false, 0).strayCount)
        assertEquals(1, HeldCapturesFact(1, false, 1).strayCount)
        assertEquals(1, HeldCapturesFact(0, true, 1).strayCount)
        assertEquals(3, HeldCapturesFact(2, true, 3).strayCount)
    }

    @Test
    fun it_survives_the_binder_as_one_line() {
        val fact = HeldCapturesFact(2, true, 3)
        assertEquals("registry=2;handoff=true;audit=3", fact.encode())
        assertEquals(fact, HeldCapturesFact.decode(fact.encode()))
    }

    @Test
    fun an_answer_that_is_missing_or_garbled_is_unknown_not_zero() {
        assertNull(HeldCapturesFact.decode(null))
        assertNull(HeldCapturesFact.decode(""))
        assertNull(HeldCapturesFact.decode("refused"))
        assertNull(HeldCapturesFact.decode("registry=x;handoff=true;audit=1"))
    }

    @Test
    fun the_typed_fragment_reads_the_same_words_as_describe() {
        for (fact in listOf(HeldCapturesFact(0, false, 0), HeldCapturesFact(2, true, 3), HeldCapturesFact(1, false, 9))) {
            assertEquals(fact.describe(), fact.line().render())
        }
    }
}
