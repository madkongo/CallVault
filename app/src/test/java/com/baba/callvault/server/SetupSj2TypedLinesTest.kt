/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.ModeCapability
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.FailureText
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-B2 SJ2 (BabApps #484): the launcher's and the connection's setup lines are typed. Each golden spells the OLD text out with the old
 * formula and holds the typed line to it, so a template that drifts fails here. The five lines that changed on purpose say what the new
 * text is: the APK path became a closed install-kind word, a mode change names the class that asked, and a drop reason is a closed list.
 * The journal tests go through the real writer, where the report redactor sees the line: a long number must survive it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupSj2TypedLinesTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun fresh() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After fun clean() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    private fun journal(): String = SetupJournal.readForReport().orEmpty()

    private fun fail(message: String) = IllegalStateException(message)

    private fun render(t: SetupLines, vararg args: Arg) = SafeLine.of(t, *args).render()

    // ---- RecorderConnection ----

    @Test
    fun `the connection lines keep the old text`() {
        val e = fail("boom")
        assertEquals("Daemon binder died; clearing RecorderConnection", render(SetupLines.RC_BINDER_DIED))
        assertEquals("RecorderConnection received daemon binder", render(SetupLines.RC_RECEIVED_BINDER))
        assertEquals("onConnected hook failed: ${FailureText.describe(e)}", render(SetupLines.RC_ON_CONNECTED_FAILED, Arg.failure(e)))
        assertEquals("onDeath hook failed: ${FailureText.describe(e)}", render(SetupLines.RC_ON_DEATH_FAILED, Arg.failure(e)))
        assertEquals(
            "The old recorder's binder died while its successor is arriving; waiting for the successor",
            render(SetupLines.RC_SUCCESSOR_ARRIVING),
        )
        assertEquals("A previous recorder's binder died; the current one is alive - keeping it", render(SetupLines.RC_KEEPING_CURRENT))
        assertEquals(
            "A recorder death was reported but this process held no recorder; not counted as one it saw die",
            render(SetupLines.RC_DEATH_NOT_HELD),
        )
    }

    @Test
    fun `a failure says its class and our frame and never its message`() {
        val e = IllegalStateException("contact Dana Cohen at 0501234567")
        val line = render(SetupLines.RC_ON_CONNECTED_FAILED, Arg.failure(e))
        assertFalse(line, line.contains("Dana") || line.contains("0501234567"))
        assertTrue(line, line.startsWith("onConnected hook failed: IllegalStateException"))
    }

    // ---- drop reasons ----

    @Test
    fun `every drop reason prints the old text`() {
        assertEquals("the held recorder binder is dead (M2)", DropReasons.heldDeadLaunch().render())
        assertEquals("call bring-up: the held recorder binder is dead", DropReasons.heldDeadCall().render())
        assertEquals("debug fault bringup_host_dies_at_start", DropReasons.debugFaultHostDies().render())
        assertEquals("the built-in daemon did not answer destroy() and was ended by pid", DropReasons.wedgedEndedByPid().render())
        assertEquals("it is running from an APK that was replaced", DropReasons.apkReplaced().render())
        assertEquals("the user stopped recording", DropReasons.userStopped().render())
        assertEquals("the microphone stayed on after a call", DropReasons.micStayedOn().render())
        assertEquals(
            "it belongs to STANDALONE, and we are switching to SHIZUKU",
            DropReasons.belongsTo(PrivilegedMode.STANDALONE, PrivilegedMode.SHIZUKU).render(),
        )
        assertEquals(
            "the switch to SHIZUKU did not come up; restoring the previous mode",
            DropReasons.switchDidNotComeUp(PrivilegedMode.SHIZUKU).render(),
        )
        assertEquals(
            "Dropping a live recorder binder on purpose: the user stopped recording",
            render(SetupLines.RC_DROPPING, Arg.line(DropReasons.userStopped())),
        )
    }

    @Test
    fun `a long switch id is logged whole or as the big word, never wrapped`() {
        assertEquals("7", Arg.seq(7L).render())
        assertEquals("<big>", Arg.seq(5_000_000_000L).render())
        assertEquals("<big>", Arg.seq(4_294_967_297L).render())
    }

    // ---- the binder provider ----

    @Test
    fun `the provider lines keep the old text`() {
        val e = fail("x")
        assertEquals("RecorderBinderProvider onCreate (pid=4321 uid=10234)", render(SetupLines.BP_ON_CREATE, Arg.pid(4321), Arg.uid(10234)))
        assertEquals("Provider.call ignored (null extras)", render(SetupLines.BP_NULL_EXTRAS))
        assertEquals("Provider.call ignored an unknown method", render(SetupLines.BP_UNKNOWN_METHOD))
        assertEquals("sendHandoff: IAudioRecord binder null", render(SetupLines.BP_HANDOFF_NULL_BINDER))
        assertEquals("sendBinder: BinderContainer or its IBinder was null (classloader/SELinux?)", render(SetupLines.BP_BINDER_NULL))
        assertEquals(
            "sendBinder: a standalone daemon arrived while in Shizuku mode; refusing it and telling it to exit",
            render(SetupLines.BP_STANDALONE_IN_SHIZUKU),
        )
        assertEquals("Could not stop the refused daemon: ${FailureText.describe(e)}", render(SetupLines.BP_REFUSED_STOP_FAILED, Arg.failure(e)))
        assertEquals(
            "received daemon binder uid=10234 pid=4321 alive=true verdict=ACCEPTED",
            render(SetupLines.BP_RECEIVED, Arg.uid(10234), Arg.pid(4321), Arg.flag(true), Arg.code(SuccessorArrival.Verdict.ACCEPTED)),
        )
        assertEquals("linkToDeath failed (binder may already be dead): ${FailureText.describe(e)}", render(SetupLines.BP_LINK_FAILED, Arg.failure(e)))
        assertEquals(
            "a recorder carrying a respawn nonce was refused (the nonce is not the one asked for); telling it to exit",
            render(SetupLines.BP_NONCE_REFUSED, Arg.line(SafeLine.of(com.baba.callvault.utils.safelog.templates.SwitchLines.SW_RW_NONCE))),
        )
    }

    @Test
    fun `a hand-over names the kind of APK and never its path`() {
        val installed = "/data/app/~~AbC123xyz==/com.baba.callvault-Qw9zXy==/base.apk"
        assertEquals(
            "A running recorder (apk=installed) handed over its binder at app start; reusing it, no ADB launch",
            render(SetupLines.BP_HANDOVER_REUSED, ApkKindWord.of(installed, installed)),
        )
        assertEquals(
            "A running recorder handed over its binder at app start; not taking it: STALE_APK (its apk=pushed)",
            render(SetupLines.BP_HANDOVER_REFUSED, Arg.code(DaemonReuse.Verdict.STALE_APK), ApkKindWord.of("/data/local/tmp/callvault.apk", installed)),
        )
        assertEquals("other", ApkKindWord.of("/somewhere/else.apk", installed).render())
        assertEquals("unreadable", ApkKindWord.of(null, installed).render())
        assertEquals("a build too old to say", ApkKindWord.orTooOld(null, installed).render())
        assertFalse(ApkKindWord.of(installed, installed).render().contains("/data/app"))
        // `installed` is this install's own APK, matched exactly: another app's, a sibling's or a look-alike under /data/app reads `other`.
        assertEquals("other", ApkKindWord.of("/data/app/~~Zz==/com.other.callvault-Qq==/base.apk", installed).render())
        assertEquals("other", ApkKindWord.of("/data/app/~~AbC123xyz==/com.baba.callvault-Qw9zXy==/base.apk.bak", installed).render())
        assertEquals("other", ApkKindWord.of("/data/app/../data/local/tmp/x.apk", installed).render())
    }

    // ---- Shizuku ----

    @Test
    fun `the Shizuku lines keep the old text`() {
        val e = fail("x")
        val d = FailureText.describe(e)
        assertEquals("requestPermission failed: $d", render(SetupLines.SB_REQUEST_FAILED, Arg.failure(e)))
        assertEquals("Could not listen for the Shizuku permission answer: $d", render(SetupLines.SB_LISTEN_FAILED, Arg.failure(e)))
        assertEquals("Shizuku is not running; nothing to bind to", render(SetupLines.SB_NOT_RUNNING))
        assertEquals("Shizuku permission has not been granted", render(SetupLines.SB_NO_PERMISSION))
        assertEquals("Already bound", render(SetupLines.SB_ALREADY_BOUND))
        assertEquals("The Shizuku binding is stale (recorder died); binding again", render(SetupLines.SB_STALE_DIED))
        assertEquals("The Shizuku binding is stale (recorder never answered); binding again", render(SetupLines.SB_STALE_NEVER_ANSWERED))
        assertEquals("unbindUserService (stale) failed: $d", render(SetupLines.SB_UNBIND_STALE_FAILED, Arg.failure(e)))
        assertEquals("debug fault: dropping the Shizuku delivery", render(SetupLines.SB_DEBUG_FAULT_DROP))
        assertEquals("Shizuku's recorder service disconnected", render(SetupLines.SB_DISCONNECTED))
        assertEquals("bindUserService failed: $d", render(SetupLines.SB_BIND_FAILED, Arg.failure(e)))
        assertEquals("Ignoring a recorder binder for a binding that was already stopped", render(SetupLines.SB_IGNORED_STOPPED))
        assertEquals("Shizuku returned a dead binder for the recorder service", render(SetupLines.SB_DEAD_BINDER))
        assertEquals("Shizuku started the recorder service", render(SetupLines.SB_STARTED))
        assertEquals("unbindUserService (refused delivery) failed: $d", render(SetupLines.SB_UNBIND_REFUSED_FAILED, Arg.failure(e)))
        assertEquals("linkToDeath failed: $d", render(SetupLines.SB_LINK_FAILED, Arg.failure(e)))
        assertEquals("Shizuku died; dropping the stale recorder binding", render(SetupLines.SB_DIED))
        assertEquals("unbindUserService failed: $d", render(SetupLines.SB_UNBIND_FAILED, Arg.failure(e)))
    }

    // ---- RecorderBackend ----

    @Test
    fun `the backend lines keep the old text`() {
        val e = fail("x")
        val d = FailureText.describe(e)
        assertEquals(
            "Gave up on retiring the Shizuku recorder: another recorder start was still running after 40000ms",
            render(SetupLines.RB_LOCK_GAVE_UP, Arg.line(SafeLine.of(SetupLines.RB_LOCK_RETIRE)), Arg.ms(40_000)),
        )
        assertEquals("checking the Shizuku recorder's APK", SafeLine.of(SetupLines.RB_LOCK_CHECK_APK).render())
        assertEquals("retiring the Shizuku recorder for a switch", SafeLine.of(SetupLines.RB_LOCK_RETIRE_FOR_SWITCH).render())
        assertEquals("stopping the Shizuku target for a restore", SafeLine.of(SetupLines.RB_LOCK_STOP_TARGET).render())
        assertEquals("starting the Shizuku recorder", SafeLine.of(SetupLines.RB_LOCK_START).render())
        assertEquals("Recording is STOPPED by the user: not bringing the recorder up", render(SetupLines.RB_RECORDING_STOPPED))
        assertEquals("The user service did not answer destroy(): $d", render(SetupLines.RB_DESTROY_NO_ANSWER, Arg.failure(e)))
        assertEquals("Could not stop the Shizuku service: $d", render(SetupLines.RB_STOP_SHIZUKU_FAILED, Arg.failure(e)))
        assertEquals("Previous recorder is gone", render(SetupLines.RB_PREVIOUS_GONE))
        assertEquals("The previous recorder is still connected after 3000ms", render(SetupLines.RB_PREVIOUS_STILL_CONNECTED, Arg.ms(3_000)))
        assertEquals(
            "Switch to SHIZUKU complete: connected=true voipArmed=false voipTimedOut=false",
            render(SetupLines.RB_SWITCH_COMPLETE, Arg.code(PrivilegedMode.SHIZUKU), Arg.flag(true), Arg.flag(false), Arg.flag(false)),
        )
        assertEquals("Mode unchanged (STANDALONE); leaving the running recorder alone", render(SetupLines.RB_MODE_UNCHANGED, Arg.code(PrivilegedMode.STANDALONE)))
        assertEquals("Could not clear the wedged daemon: IllegalStateException", render(SetupLines.RB_WEDGED_CLEAR_FAILED, Arg.cls(e)))
        assertEquals("Privileged mode is now STANDALONE", render(SetupLines.RB_MODE_IS_NOW, Arg.code(PrivilegedMode.STANDALONE)))
        assertEquals("Shizuku cannot serve a recorder right now: NOT_RUNNING", render(SetupLines.RB_SHIZUKU_NOT_READY, Arg.code(ShizukuStatus.NOT_RUNNING)))
        assertEquals("Shizuku did not hand back a recorder binder within 10000ms", render(SetupLines.RB_SHIZUKU_BIND_TIMEOUT, Arg.ms(10_000)))
    }

    @Test
    fun `the capability lines keep the old list`() {
        val caps = setOf(ModeCapability.RESILIENT_RECORDING, ModeCapability.VOIP_RECORDING)
        assertEquals(
            "Turned back on (supported again in STANDALONE): ${caps.joinToString()}",
            render(SetupLines.RB_TURNED_BACK_ON, Arg.code(PrivilegedMode.STANDALONE), Arg.list(caps.map { Arg.code(it) }, ListSep.COMMA)),
        )
        assertEquals(
            "Turned off (unsupported in SHIZUKU): ${caps.joinToString()}",
            render(SetupLines.RB_TURNED_OFF, Arg.code(PrivilegedMode.SHIZUKU), Arg.list(caps.map { Arg.code(it) }, ListSep.COMMA)),
        )
    }

    @Test
    fun `the running-from line says the kind of APK or that the build is too old`() {
        assertEquals(
            "The recorder is running from pushed, not the installed APK",
            render(SetupLines.RB_RUNNING_FROM, ApkKindWord.orTooOld("/data/local/tmp/callvault-debug.apk", "/data/app/x/base.apk")),
        )
        assertEquals(
            "The recorder is running from a build too old to say, not the installed APK",
            render(SetupLines.RB_RUNNING_FROM, ApkKindWord.orTooOld(null, "/data/app/x/base.apk")),
        )
    }

    @Test
    fun `the mode change line names both modes and the class that asked`() {
        assertEquals(
            "Mode change: SHIZUKU -> STANDALONE, triggered by privileged-mode-sub-section",
            render(SetupLines.RB_MODE_CHANGE, Arg.code(PrivilegedMode.SHIZUKU), Arg.code(PrivilegedMode.STANDALONE), Arg.code(ModeChangeTrigger.of("PrivilegedModeSubSectionKt\$PrivilegedModeSubSection\$1.invoke")!!)),
        )
        assertEquals(
            "Mode change: STANDALONE -> SHIZUKU, triggered by ModeSwitchRunner.restore(id=7)",
            render(SetupLines.RB_MODE_CHANGE_RESTORE, Arg.code(PrivilegedMode.STANDALONE), Arg.code(PrivilegedMode.SHIZUKU), Arg.seq(7L)),
        )
        assertEquals(
            "Mode change: STANDALONE -> SHIZUKU, triggered by a class outside the list (name of 12 chars)",
            render(SetupLines.RB_MODE_CHANGE_UNLISTED, Arg.code(PrivilegedMode.STANDALONE), Arg.code(PrivilegedMode.SHIZUKU), Arg.count(12)),
        )
    }

    // ---- the launcher ----

    @Test
    fun `the launcher lines keep the old text`() {
        val e = fail("x")
        assertEquals("Attempt 2/3: ADB not connected; retrying", render(SetupLines.LA_NOT_CONNECTED, Arg.seq(2), Arg.seq(3)))
        assertEquals("Attempt 2/3: loopback shell not ready (adbd restarting); retrying", render(SetupLines.LA_SHELL_NOT_READY, Arg.seq(2), Arg.seq(3)))
        assertEquals("Attempt 1/3: binder not delivered within 8000ms", render(SetupLines.LA_BINDER_NOT_DELIVERED, Arg.seq(1), Arg.seq(3), Arg.ms(8_000)))
        assertEquals("ensureServerRunning gave up after 3 attempts; connected=false", render(SetupLines.LA_GAVE_UP, Arg.seq(3), Arg.flag(false)))
        assertEquals("Recorder daemon connected on attempt 2; binder available", render(SetupLines.LA_CONNECTED_ON_ATTEMPT, Arg.seq(2)))
        assertEquals("Attempt 2: could not check adbd: ${FailureText.describe(e)}", render(SetupLines.LA_ADBD_CHECK_FAILED, Arg.seq(2), Arg.failure(e)))
        assertEquals("audio mode at launch: 3", render(SetupLines.LA_AUDIO_MODE, Arg.status(3)))
        assertEquals(
            "Attempt 1 drain ended (expected for detached &): ${FailureText.describe(e)}",
            render(SetupLines.LA_DRAIN_ENDED, Arg.seq(1), Arg.failure(e)),
        )
        assertEquals(
            "Attempt 1: left a recording daemon alone, no second one launched; its binder arrived",
            render(SetupLines.LA_LEFT_RECORDING_ARRIVED, Arg.seq(1)),
        )
        assertEquals(
            "Attempt 1: left a recording daemon alone, no second one launched; its binder has NOT arrived yet",
            render(SetupLines.LA_LEFT_RECORDING_NOT_YET, Arg.seq(1)),
        )
        assertEquals(
            "Waited up to 5000ms for a running recorder to hand over its binder (process age 1200ms): NONE",
            render(SetupLines.LA_WAITED_HANDOVER, Arg.ms(5_000), Arg.ms(1_200), Arg.code(RecorderServerLauncher.Poll.NONE)),
        )
    }

    @Test
    fun `the launch line keeps the marker the battery section counts and names the kind of APK`() {
        assertEquals(
            "Attempt 1: launching recorder daemon. apk=installed",
            render(SetupLines.LA_LAUNCH_ATTEMPT, Arg.seq(1), ApkKindWord.of("/data/app/~~AbC123xyz==/com.baba.callvault-Qw9zXy==/base.apk", "/data/app/~~AbC123xyz==/com.baba.callvault-Qw9zXy==/base.apk")),
        )
    }

    @Test
    fun `the heavy-lock holder is a thread name or someone`() {
        assertEquals(
            "Not launching: the heavy ADB lock is held by someone and this caller stopped waiting",
            render(SetupLines.LA_LOCK_HELD, Arg.line(SafeLine.of(SetupLines.LA_LOCK_HELD_SOMEONE))),
        )
        assertEquals(
            "Not launching: the heavy ADB lock is held by main and this caller stopped waiting",
            render(SetupLines.LA_LOCK_HELD, Arg.threadName("main")),
        )
    }

    @Test
    fun `shell output of the launch is a skeleton, never the raw text`() {
        val raw = "app_process: /data/app/~~SecretDir==/com.baba.callvault-Zz==/base.apk 0501234567"
        val line = render(SetupLines.LA_LAUNCH_OUTPUT, Arg.seq(1), Arg.skeleton(raw))
        assertTrue(line, line.startsWith("[launch] other line 1: "))
        assertFalse(line, line.contains("SecretDir") || line.contains("0501234567"))
    }

    // ---- the real journal writer: long numbers must survive the report redactor ----

    @Test
    fun `a pid, a uid and long times survive the journal writer`() {
        SetupLog.i(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.BP_ON_CREATE, Arg.pid(1234567), Arg.uid(10234)))
        SetupLog.i(SetupTag.RECORDER_CONN, SafeLine.of(SetupLines.BP_RECEIVED, Arg.uid(10234), Arg.pid(1234567), Arg.flag(true), Arg.code(SuccessorArrival.Verdict.ACCEPTED)))
        SetupLog.i(
            SetupTag.RECORDER_LAUNCHER,
            SafeLine.of(SetupLines.LA_WAITED_HANDOVER, Arg.ms(18_000_000), Arg.ms(123_456_789), Arg.code(RecorderServerLauncher.Poll.CONNECTED)),
        )
        SetupLog.w(SetupTag.RECORDER_BACKEND, SafeLine.of(SetupLines.RB_LOCK_GAVE_UP, Arg.line(SafeLine.of(SetupLines.RB_LOCK_START)), Arg.ms(40_000_000)))
        val text = journal()
        assertTrue(text, text.contains("RecorderBinderProvider onCreate (pid=1234567 uid=10234)"))
        assertTrue(text, text.contains("received daemon binder uid=10234 pid=1234567 alive=true verdict=ACCEPTED"))
        assertTrue(text, text.contains("Waited up to 18000000ms for a running recorder to hand over its binder (process age 123456789ms): CONNECTED"))
        assertTrue(text, text.contains("after 40000000ms"))
    }

    @Test
    fun `every SJ2 line reaches the journal once through the typed writer`() {
        SetupLog.i(SetupTag.RECORDER_LAUNCHER, SafeLine.of(SetupLines.LA_LAUNCH_ATTEMPT, Arg.seq(1), ApkKindWord.of("/data/app/x/com.baba.callvault-y/base.apk", "/data/app/x/com.baba.callvault-y/base.apk")))
        SetupLog.i(SetupTag.SETUP_MODE, SafeLine.of(SetupLines.RB_MODE_CHANGE, Arg.code(PrivilegedMode.SHIZUKU), Arg.code(PrivilegedMode.STANDALONE), Arg.code(ModeChangeTrigger.UNKNOWN)))
        val lines = journal().lines().filter { it.contains("launching recorder daemon") || it.contains("Mode change:") }
        assertEquals(lines.toString(), 2, lines.size)
        assertTrue(lines.toString(), lines.any { it.endsWith("CV:RecorderLauncher: Attempt 1: launching recorder daemon. apk=installed") })
        assertTrue(lines.toString(), lines.any { it.endsWith("CV:SetupMode: Mode change: SHIZUKU -> STANDALONE, triggered by unknown") })
    }
}
