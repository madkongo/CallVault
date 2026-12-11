/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #545 S1-H5: the four audio dumps 5 s into every VoIP call fed only the debug log; they are taken only when that log is on. */
class RouteDiagnosticDumpsTest {
    private fun run(loggingOn: Boolean, answer: (String) -> String?): Pair<List<String>, List<String>> {
        val asked = ArrayList<String>(); val logged = ArrayList<String>()
        RouteDiagnosticDumps.take(loggingOn, { k -> asked += k; answer(k) }, { logged += it })
        return asked to logged
    }

    @Test fun `debug logging off takes no dump at all`() {
        val (asked, logged) = run(false) { "x" }
        assertEquals(emptyList<String>(), asked); assertEquals(emptyList<String>(), logged)
    }

    @Test fun `debug logging on takes the same four dumps as before and logs the same lines`() {
        val (asked, logged) = run(true) { k -> if (k == "audio_latency") "a\n\n b " else "l1\nl2\nl3" }
        assertEquals(listOf("audio_latency", "voip_policy", "voip_players", "voip_tracks"), asked)
        assertEquals("App-call output threads: a | b", logged.first())
        assertTrue(logged.toString(), logged.any { it.startsWith("App-call voip_policy [1]: l1 | l2 | l3") })
    }

    @Test fun `an unavailable dump is said as unavailable, as before`() {
        val (_, logged) = run(true) { null }
        assertEquals("App-call output threads: (unavailable)", logged.first())
        assertTrue(logged.toString(), logged.contains("App-call voip_policy: (unavailable)"))
    }
}
