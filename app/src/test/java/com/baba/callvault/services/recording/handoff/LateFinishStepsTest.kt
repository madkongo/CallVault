/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Review C110 (fix round 2): while a handoff encoder is still writing at the call's end, the recording service must stay in the
 * foreground until the file is finished and the after-call steps have run; only then may it stop itself, and it must, whatever
 * went wrong on the way.
 */
class LateFinishStepsTest {

    @Test
    fun `the service stops itself only after the encoder was waited for and the after-call steps ran`() {
        val order = mutableListOf<String>()
        LateFinishSteps.run({ order += "complete" }, { order += "after" }, { order += "end" })
        assertEquals(listOf("complete", "after", "end"), order)
    }

    @Test
    fun `a failure while finishing still runs the after-call steps and still ends the service`() {
        val order = mutableListOf<String>()
        LateFinishSteps.run({ order += "complete"; throw IllegalStateException("boom") }, { order += "after" }, { order += "end" })
        assertEquals(listOf("complete", "after", "end"), order)
    }

    @Test
    fun `a failure in the after-call steps still ends the service`() {
        val order = mutableListOf<String>()
        LateFinishSteps.run({ order += "complete" }, { order += "after"; throw IllegalStateException("boom") }, { order += "end" })
        assertEquals(listOf("complete", "after", "end"), order)
    }
}
