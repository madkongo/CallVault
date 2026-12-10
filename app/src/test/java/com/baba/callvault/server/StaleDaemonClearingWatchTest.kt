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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.baba.callvault.services.recording.callwatch.CallWatchDisk

/** rv-callwatch-build-gp H3 + fix round 2 N1: the stale-daemon clear spares a recorder only while it is capturing a watch call. */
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
        val env = Env(WatchSpares(live = true, livePids = setOf(27774)))
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
    }

    @Test fun `a live watch capture is spared past the usual patience, the watch ends it on its own caps`() {
        val env = Env(WatchSpares(live = true, livePids = emptySet()), spareOk = false)
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
    }

    // Through the real disk read (CallWatchDisk.watchSpares), so the spare folder's facts decide, as in production.
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private fun spareDir(growing: Boolean, facts: String): WatchSpares {
        val dir = tmp.newFolder("spare")
        java.io.File(dir, "a1.audio").apply { writeText("audio"); setLastModified(if (growing) now - 1_000 else now - 600_000) }
        java.io.File(dir, "a1.facts").writeText(facts)
        return CallWatchDisk.watchSpares(dir, now) { it.length() }
    }

    @Test fun `N1 - a growing spare whose writer the scan no longer lists spares nothing`() {
        val env = Env(spareDir(growing = true, facts = "v=1;id=a1;host_pid=999;start_wall=${now - 60_000}\n"))
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
    }

    @Test fun `N1 - a growing spare whose writer the scan lists is spared`() {
        val env = Env(spareDir(growing = true, facts = "v=1;id=a1;host_pid=27774;start_wall=${now - 60_000}\n"))
        assertFalse(StaleDaemonClearing.clear(env))
        assertEquals(0, env.kills)
    }

    @Test fun `N1 - an ENDED spare never spares its recorder, even in a long call audio mode`() {
        // Today's clear then: the staging file is not growing, so the daemon is killed and relaunched; the spare is rescued from disk.
        val env = Env(spareDir(growing = false, facts = "v=1;id=a1;end_cause=idle;host_pid=27774\n"), inCallValue = true)
        assertTrue(StaleDaemonClearing.clear(env))
        assertEquals(1, env.kills)
        assertEquals(0, env.spared)
    }
}
