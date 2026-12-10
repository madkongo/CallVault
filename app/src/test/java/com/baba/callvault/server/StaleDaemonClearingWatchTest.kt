/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import com.baba.callvault.server.StaleDaemonClearing.Staging
import com.baba.callvault.server.StaleDaemonClearing.WatchSpares
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** rv-callwatch-build-gp H3: the stale-daemon clear spares a recorder that holds a live or an ended call-watch spare. */
class StaleDaemonClearingWatchTest {
    private class Env(
        val watch: WatchSpares,
        val inCallValue: Boolean? = false,
        val probe: String? = "27774 app_process / com.baba.callvault.server.RecorderServer \ncv-end\n",
        val spareOk: Boolean = true,
    ) : StaleDaemonClearing.Env {
        var kills = 0
        var spared = 0
        val lines = mutableListOf<String>()
        override fun staging() = Staging(null, false, SafeLine.of(RecorderLines.RS_SDC_DETAIL_NO_SESSION))
        override fun watchSpares() = watch
        override fun inCall() = inCallValue
        override fun probeOutput(): String? = if (kills > 0) "cv-end\n" else probe
        override fun kill() { kills++ }
        override fun log(line: SafeLine) { lines += line.render() }
        override fun warn(line: SafeLine) { lines += line.render() }
        override fun spareAllowed(inCall: Boolean?) = spareOk
        override fun noteSpared() { spared++ }
        override fun pause(ms: Long) = Unit
        override fun orphanCallEnded() = false
    }

    @Test fun `a recorder capturing a watch call is never killed, even when the audio mode reads no call`() {
        val env = Env(WatchSpares(live = true, hostPids = emptySet()))
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
    }

    @Test fun `a live watch capture is spared past the usual patience, the watch ends it on its own caps`() {
        val env = Env(WatchSpares(live = true, hostPids = emptySet()), spareOk = false)
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
    }

    @Test fun `a recorder holding an ended watch spare is spared`() {
        val env = Env(WatchSpares(live = false, hostPids = setOf(27774)))
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
        assertTrue(env.lines.any { it.contains("27774") })
    }

    @Test fun `an ended spare whose recorder is gone does not stop the launch`() {
        val env = Env(WatchSpares(live = false, hostPids = setOf(999)))
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
    }

    @Test fun `sparing for an ended spare is bounded by the usual patience`() {
        val env = Env(WatchSpares(live = false, hostPids = setOf(27774)), spareOk = false)
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
    }
}
