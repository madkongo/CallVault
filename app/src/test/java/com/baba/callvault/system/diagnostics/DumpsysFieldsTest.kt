/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.9): the audio, app-op and process sections print only the parsed fields, a package only when it
 * is ours, `android`, `com.android.shell` or a known calling app, and a command's base name only when the whole name is
 * known. Another installed app is an inventory of the user's phone.
 */
class DumpsysFieldsTest {

    @Test
    fun theAudioSectionNamesOnlyKnownPackages() {
        val dump = "  rec start riid:7 uid:10099 session:41 src:MIC not silenced pack:com.secret.dating\n" +
            "  rec start riid:8 uid:10123 session:42 src:VOICE_COMMUNICATION not silenced pack:com.whatsapp\n" +
            "  rec start riid:9 uid:2000 session:43 src:VOICE_CALL not silenced pack:com.android.shell\n"
        val out = RecordActivityReport.render(dump, RecorderUid.SHELL)
        assertFalse(out, out.contains("com.secret.dating"))
        assertTrue(out, out.contains("riid=7 uid=10099 session=41 src=MIC pack=another app (uid 10099)"))
        assertTrue(out, out.contains("pack=com.whatsapp"))
        assertTrue(out, out.contains("pack=com.android.shell"))
        assertFalse(out, out.contains("not silenced"))
    }

    @Test
    fun theAppOpSectionNamesOnlyKnownPackages() {
        val dump = "Uid 10099:\n  Package com.secret.dating:\n    RECORD_AUDIO (allow):\n      Running start at: +1m\n" +
            "Uid 10234:\n  Package com.baba.callvault:\n    RECORD_AUDIO (allow):\n      Running start at: +2m\n"
        val out = MicOpReport.render(dump, RecorderUid.SHELL)
        assertFalse(out, out.contains("com.secret.dating"))
        assertTrue(out, out.contains("uid=10099 pack=another app (uid 10099) op=RECORD_AUDIO"))
        assertTrue(out, out.contains("pack=com.baba.callvault op=RECORD_AUDIO"))
    }

    @Test
    fun processListsShowUserPidAndAKnownBaseNameOnly() {
        val ps = """
            USER           PID ARGS
            shell         5000 app_process / com.baba.callvault.server.RecorderServer --secret-arg
            shell         5100 /data/local/tmp/app_process64 / com.genymobile.scrcpy.Server 2.0 log_level=info
            shell         5200 /data/data/com.termux/files/usr/bin/bash /sdcard/Dana-scripts/run.sh
            u0_a234       4300 com.baba.callvault:recorder
        """.trimIndent()
        val recorders = RecorderProcessReport.render(ps)
        assertTrue(recorders, recorders.contains("shell 5000 app_process (CallVault's recorder)"))
        assertTrue(recorders, recorders.contains("shell 5100 app_process64 (not CallVault's)"))
        assertTrue(recorders, recorders.contains("u0_a234 4300 com.baba.callvault:recorder"))
        val shell = MicOpReport.shellProcesses(ps)
        assertTrue(shell, shell.contains("shell 5200 [other]"))
        listOf("--secret-arg", "scrcpy", "termux", "Dana", "log_level").forEach {
            assertFalse("kept '$it': $recorders", recorders.contains(it))
            assertFalse("kept '$it': $shell", shell.contains(it))
        }
        assertEquals("[other]", RecorderProcessReport.shownName("app_processX / x"))
    }

    /** Round 2 (G-M1): a leftover of our recorder's scrcpy capture child is CallVault's, never "not CallVault's". */
    @Test
    fun aLeftoverScrcpyCaptureChildIsCallVaults() {
        val ps = """
            USER           PID ARGS
            shell         5300 app_process / com.genymobile.scrcpy.Server 3.3.1 log_level=info video=false audio=true control=false tunnel_forward=true scid=1a2b3c4d audio_source=voice_call
            shell         5400 app_process / com.genymobile.scrcpy.Server 3.3.1 log_level=info video=true audio=true control=true
            u0_a99        5500 app_process / com.genymobile.scrcpy.Server 3.3.1 video=false audio=true control=false
        """.trimIndent()
        val out = RecorderProcessReport.render(ps)
        assertTrue(out, out.contains("3 running"))
        // No recorder of ours runs beside it: most likely our leftover (round 3).
        assertTrue(out, out.contains("shell 5300 app_process (likely CallVault's: an audio-only scrcpy while CallVault's recorder is not running)"))
        val withRecorder = RecorderProcessReport.render(ps + "\nshell 5000 app_process / com.baba.callvault.server.RecorderServer")
        assertTrue(withRecorder, withRecorder.contains("shell 5300 app_process (CallVault's recorder's scrcpy capture, by its arguments)"))
        assertTrue(out, out.contains("shell 5400 app_process (not CallVault's)"))
        assertTrue(out, out.contains("u0_a99 5500 app_process (not CallVault's)"))
        assertFalse(out, out.contains("scid") || out.contains("voice_call"))
        assertTrue(MicOpReport.shellProcesses(ps), MicOpReport.shellProcesses(ps).contains("shell 5300 app_process (CallVault's recorder's scrcpy capture, by its arguments)"))
    }
}
