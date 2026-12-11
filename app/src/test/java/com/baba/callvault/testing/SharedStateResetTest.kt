package com.baba.callvault.testing

import com.baba.callvault.integrations.adb.AdbPairingService
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.ConnectPortFinder
import com.baba.callvault.utils.SetupJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** G04-C: every process-wide static the pairing / connect-port work added is cleared by [SharedStateReset.resetAll]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedStateResetTest {
    @Test
    fun `resetAll clears a hung BoundedCall slot, the pairing flag and the port finder's counters`() {
        val release = AtomicBoolean(false)
        val started = CountDownLatch(1)
        try {
            // A worker that ignores the interrupt keeps its slot after the caller gave up, as a hung socket read does.
            BoundedCall.run(BoundedName.RECORDER_SETTING_READ, 50L) {
                started.countDown()
                while (!release.get()) { try { Thread.sleep(5) } catch (_: InterruptedException) { } }
                1
            }
            started.await()
            AdbPairingService.active = true
            ConnectPortFinder.onWirelessDebuggingChanged()
            assertTrue("the slot is held before the reset", BoundedCall.isRunning(BoundedName.RECORDER_SETTING_READ))

            SharedStateReset.resetAll()

            assertFalse("the hung worker's slot is freed", BoundedCall.isRunning(BoundedName.RECORDER_SETTING_READ))
            assertFalse("the pairing service is not left alive", AdbPairingService.active)
            assertEquals("the port finder's reset count starts again", 0, ConnectPortFinder.gateResets.get())
        } finally {
            release.set(true)
        }
    }

    @Test
    fun `resetAll forgets the setup journal's repeat gate, so an identical line of an earlier test is not swallowed`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        java.io.File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
        val line = com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.SetupLines.RB_MODE_CHANGED_MID_LAUNCH)
        SetupJournal.write(com.baba.callvault.utils.SetupTag.RECORDER_BACKEND, 'W', line)

        SharedStateReset.resetAll()
        SetupJournal.init(app)
        SetupJournal.write(com.baba.callvault.utils.SetupTag.RECORDER_BACKEND, 'W', line)

        assertEquals(2, SetupJournal.readForReport().orEmpty().lines().count { it.contains("while a standalone launch ran") })
    }

    @Test
    fun `resetAll forgets the stored USB-debugging reading and its last attempt`() {
        com.baba.callvault.integrations.adb.UsbDebuggingShellRead.refreshWith(1_000L) { "1" }
        assertFalse(com.baba.callvault.integrations.adb.UsbDebuggingShellRead.dueForRead(2_000L))

        SharedStateReset.resetAll()

        assertTrue(com.baba.callvault.integrations.adb.UsbDebuggingShellRead.dueForRead(2_000L))
        assertEquals(null, com.baba.callvault.integrations.adb.UsbDebuggingShellRead.current(2_000L))
    }

    @Test
    fun `resetAll gives the waveform decode right back and forgets a page draw that failed`() {
        com.baba.callvault.data.waveform.WaveformDecodePermit.tryAcquireBackground()

        SharedStateReset.resetAll()

        assertTrue("the right is free again", com.baba.callvault.data.waveform.WaveformDecodePermit.tryAcquireBackground())
        com.baba.callvault.data.waveform.WaveformDecodePermit.release()
        assertFalse(com.baba.callvault.data.waveform.WaveformDecodePermit.pageIsWaiting)
    }

    @Test
    fun `resetAll lets the grant skip say its once-per-process line again (G06-C)`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val skip = "Self-grant of WRITE_SECURE_SETTINGS skipped"
        com.baba.callvault.server.DebugFaults.readForTest = { "grant_blocked" }
        try {
            org.robolectric.shadows.ShadowLog.clear()
            SharedStateReset.resetAll()
            com.baba.callvault.integrations.adb.AdbShell.grantSecureSettingsIfNeeded(app)
            SharedStateReset.resetAll()
            com.baba.callvault.integrations.adb.AdbShell.grantSecureSettingsIfNeeded(app)
            assertEquals(2, org.robolectric.shadows.ShadowLog.getLogs().count { it.msg.contains(skip) })
        } finally {
            com.baba.callvault.server.DebugFaults.readForTest = null
        }
    }

    @Test
    fun `resetAll forgets the live call keys, the loaded notice runs and the channel and buzz test seams (G12-C)`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        com.baba.callvault.services.recording.CallKeys.begin(com.baba.callvault.services.recording.NoticeRoute.PHONE)
        com.baba.callvault.services.recording.ErrorNoticeRuns.post(
            app, com.baba.callvault.services.recording.NoticeRoute.PHONE, com.baba.callvault.services.recording.NoticeCause.START_FAILED, 5L, 1_000L,
        )
        com.baba.callvault.system.health.ChannelState.readerOverride = { com.baba.callvault.system.health.ChannelState.Reading(com.baba.callvault.system.health.ChannelState.AlertsOff.HOLDS, null, emptyList()) }
        com.baba.callvault.services.recording.BuzzGate.readerOverride = { _, _ -> com.baba.callvault.services.recording.BuzzGate.Verdict.Buzz }

        SharedStateReset.resetAll()

        assertEquals(null, com.baba.callvault.services.recording.CallKeys.current(com.baba.callvault.services.recording.NoticeRoute.PHONE))
        assertEquals(null, com.baba.callvault.system.health.ChannelState.readerOverride)
        assertEquals(null, com.baba.callvault.services.recording.BuzzGate.readerOverride)
        // The loaded run is forgotten: the next read comes from the (now empty) file, not from memory. The commit is on the writer's queue.
        kotlinx.coroutines.runBlocking { com.baba.callvault.services.recording.ErrorNoticeRuns.lastWriteForTest()?.join() }
        app.getSharedPreferences("cv_error_notice", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(null, com.baba.callvault.services.recording.ErrorNoticeRuns.current(app, com.baba.callvault.services.recording.NoticeRoute.PHONE))
    }

    @Test
    fun `resetAll forgets the maker-screen verdict and lets the probe and tip lines be said again (G08-C)`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        SharedStateReset.resetAll()
        assertEquals(null, com.baba.callvault.system.phone.MakerBackgroundScreens.resolve(app))
        val info = android.content.pm.ActivityInfo().apply {
            val id = com.baba.callvault.system.phone.MakerBackgroundScreens.Id.entries[0]
            packageName = id.packageName
            name = id.className
            exported = true
            enabled = true
            nonLocalizedLabel = "Autostart"
            applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = id.packageName }
        }
        org.robolectric.Shadows.shadowOf(app.packageManager).addOrUpdateActivity(info)
        assertEquals("the verdict is per process", null, com.baba.callvault.system.phone.MakerBackgroundScreens.resolve(app))

        SharedStateReset.resetAll()

        assertEquals("Autostart", com.baba.callvault.system.phone.MakerBackgroundScreens.resolve(app)?.label?.toString())
    }

    @Test
    fun `resetAll stops the settings journal listening and forgets a half-collected burst (G12-A2)`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val prefs = app.getSharedPreferences(com.baba.callvault.data.AppPreferences.PREFS_FILE, android.content.Context.MODE_PRIVATE)
        var queued = 0
        com.baba.callvault.system.diagnostics.SettingsChangeJournal.scheduler = { queued++ }
        com.baba.callvault.system.diagnostics.SettingsChangeJournal.install(app)
        prefs.edit().putBoolean("carrier_recording_enabled", false).commit()
        assertEquals("a burst was collected and scheduled", 1, queued)
        assertTrue("the change posted a history write", com.baba.callvault.data.health.HistoryWrites.lastForTest() != null)

        SharedStateReset.resetAll()

        prefs.edit().putBoolean("carrier_recording_enabled", true).commit()
        assertEquals("no listener is left to schedule another flush", 1, queued)
        assertEquals("the history lane forgot its last write", null, com.baba.callvault.data.health.HistoryWrites.lastForTest())
    }

    /** G13-C: every process-wide static of the recorder's trust is cleared by [SharedStateReset.resetAll], and the swap gate is free again. */
    @Test
    fun `resetAll clears the recorder trust state`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        com.baba.callvault.server.RecorderTrustStore.secretOrCreate(app)
        com.baba.callvault.server.FallbackLaunchWindow.open()
        com.baba.callvault.server.TrustNotices.onKeyChannelFailed(app)
        com.baba.callvault.server.TrustNotices.onNotRecorded(com.baba.callvault.server.TrustNotices.NotRecorded.IDENTITY_CHECK_TIMEOUT)
        com.baba.callvault.server.TrustNotices.dismissBlocked()
        com.baba.callvault.server.DaemonTrust.install(com.baba.callvault.server.DaemonTrust.Launch("0123456789abcdef0123456789abcdef", null, false))
        com.baba.callvault.server.SwapStartGate.tryBeginSwap()
        com.baba.callvault.server.DeliveryGuard.install("/x/base.apk")
        com.baba.callvault.server.DeliveryGuard.onAppId = {}
        com.baba.callvault.server.DeliveryGuard.onHeld = {}
        com.baba.callvault.server.RespawnHandshake.shared.expect("0123456789abcdef0123456789abcdef")

        SharedStateReset.resetAll()

        org.junit.Assert.assertFalse(com.baba.callvault.server.FallbackLaunchWindow.isOpen())
        org.junit.Assert.assertFalse(com.baba.callvault.server.TrustNotices.state.value.keyChannelFailed)
        org.junit.Assert.assertEquals(com.baba.callvault.server.TrustNotices.State(), com.baba.callvault.server.TrustNotices.state.value)
        org.junit.Assert.assertNull(com.baba.callvault.server.DaemonTrust.current.secret)
        org.junit.Assert.assertFalse(com.baba.callvault.server.RespawnHandshake.shared.peek("0123456789abcdef0123456789abcdef"))
        org.junit.Assert.assertFalse("the delivery guard's install, proof cache and app-id hook are gone", com.baba.callvault.server.DeliveryGuard.isInstalledForTest())
        org.junit.Assert.assertTrue("the swap gate is free", com.baba.callvault.server.SwapStartGate.tryBeginSwap())
        com.baba.callvault.server.SwapStartGate.endSwap()
    }

    /** G08-D: the once-per-process "could not observe the grant" line is told again after [SharedStateReset.resetAll]. */
    @Test
    fun `resetAll lets the grant observation tell its failure line again`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val broken = object : android.content.ContextWrapper(app) {
            override fun getPackageManager(): android.content.pm.PackageManager = throw IllegalStateException("x")
            override fun getApplicationContext(): android.content.Context = this
        }
        com.baba.callvault.system.permissions.GrantObservations.observe(broken)
        org.junit.Assert.assertTrue("told once", com.baba.callvault.system.permissions.GrantObservations.toldForTest())

        SharedStateReset.resetAll()

        org.junit.Assert.assertFalse("told again after the reset", com.baba.callvault.system.permissions.GrantObservations.toldForTest())
    }

    /** G15-C2: a self-test latch left held by an earlier test must not refuse the next one. */
    @Test
    fun `resetAll frees the capture self-test latch`() {
        org.junit.Assert.assertTrue(com.baba.callvault.server.CaptureSelfTestGate.tryEnter())
        com.baba.callvault.server.CaptureSelfTestGate.noteRealArm()

        SharedStateReset.resetAll()

        org.junit.Assert.assertFalse(com.baba.callvault.server.CaptureSelfTestGate.realArmSeen())
        org.junit.Assert.assertTrue("the latch is free", com.baba.callvault.server.CaptureSelfTestGate.tryEnter())
        com.baba.callvault.server.CaptureSelfTestGate.leave()
    }

    /** G17-A1: the updater's gate override and the confirm watch are gone after [SharedStateReset.resetAll]. */
    @Test
    fun `resetAll clears the updater call gate override and the confirm watch`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        com.baba.callvault.system.updates.UpdateCallGate.readerOverride = { com.baba.callvault.system.updates.UpdateCallGate.Verdict.UP }
        com.baba.callvault.system.updates.UpdateConfirmWatch.registrar = com.baba.callvault.system.updates.UpdateConfirmWatch.Registrar { _, _ -> com.baba.callvault.system.updates.UpdateConfirmWatch.Handle { } }
        com.baba.callvault.system.updates.UpdateConfirmWatch.arm(app, 5)

        SharedStateReset.resetAll()

        org.junit.Assert.assertNull("the gate override is gone", com.baba.callvault.system.updates.UpdateCallGate.readerOverride)
        org.junit.Assert.assertNull("the watch is off", com.baba.callvault.system.updates.UpdateConfirmWatch.armedSessionForTest())
        org.junit.Assert.assertFalse(com.baba.callvault.system.updates.UpdateConfirmWatch.wasAbandonedForCall(5))
    }

    /** G07-D: the idle return's lifetime cap, its once-per-lifetime line and the test seam of the death watch are cleared by [SharedStateReset.resetAll]. */
    @Test
    fun `resetAll clears the idle return state`() {
        val env = object : com.baba.callvault.server.IdleDeathReturn.Env {
            override fun isCurrent() = true
            override fun isRecording() = false
            override fun mainProcessRunning(): Boolean? = false
            override fun isStopped(): Boolean? = false
            override fun deliver() = true
            override fun nowMs() = System.nanoTime() / 1_000_000L
            override fun sleep(ms: Long) = true
            override fun say(line: com.baba.callvault.utils.safelog.SafeLine) = Unit
        }
        com.baba.callvault.server.IdleDeathReturn.run(env)
        com.baba.callvault.server.AppStartBinderSender.idleReturnForTest = { }
        org.junit.Assert.assertEquals(3, com.baba.callvault.server.IdleDeathReturn.deliveriesLast24h(System.nanoTime() / 1_000_000L))

        SharedStateReset.resetAll()

        org.junit.Assert.assertEquals("the 24-hour count starts again", 0, com.baba.callvault.server.IdleDeathReturn.deliveriesLast24h(System.nanoTime() / 1_000_000L))
        org.junit.Assert.assertNull("the idle seam is gone", com.baba.callvault.server.AppStartBinderSender.idleReturnForTest)
    }

    /** G04-E (#124): the ring window, the keep-alive's delayed-work hook and the said-line of "only during calls" are gone after [SharedStateReset.resetAll]. */
    @Test
    fun `resetAll closes the during-calls window and drops its hook`() {
        com.baba.callvault.integrations.adb.DuringCallsWd.onCallSignal(nowElapsed = 10L)
        com.baba.callvault.integrations.adb.DuringCallsWd.postDelayed = { }

        SharedStateReset.resetAll()

        org.junit.Assert.assertNull(com.baba.callvault.integrations.adb.DuringCallsWd.postDelayed)
    }

    /** G04-E r1: the ring ping's handler and its same-call memory are process-wide too. */
    @Test
    fun `resetAll drops the ring ping handler`() {
        com.baba.callvault.integrations.adb.RecorderRingPing.handler = { }

        SharedStateReset.resetAll()

        org.junit.Assert.assertNull(com.baba.callvault.integrations.adb.RecorderRingPing.handler)
    }

    /** G06-D: the death streak, the no-binder streak, the start-up trace's watermark and the self-check's per-APK set start again. */
    @Test
    fun `resetAll clears the death streaks and the start-up trace memory`() {
        val streak = com.baba.callvault.services.recording.DeathStreakLine.shared
        streak.onRecorderUp(Any(), 0L)
        streak.onDeath(1_000L) { com.baba.callvault.services.recording.DeathStreakLine.Facts(null, com.baba.callvault.integrations.adb.UsbDefaultMode.UNKNOWN, com.baba.callvault.services.recording.DeathStreakLine.ScreenFact.STEADY) }
        com.baba.callvault.services.recording.ShizukuNoBinderStreak.onBindOutcome(com.baba.callvault.server.ShizukuBind.BindTimedOut, 10_000L)
        com.baba.callvault.integrations.adb.AdbShell.lastReleaseDecisionLine = com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.KeepAliveLines.DS_NO_DECISION)
        com.baba.callvault.server.LaunchSelfCheck.noteVerdict("/x/base.apk")
        org.junit.Assert.assertEquals(1, streak.streakDeaths())
        org.junit.Assert.assertEquals(1, com.baba.callvault.services.recording.ShizukuNoBinderStreak.count())

        SharedStateReset.resetAll()

        org.junit.Assert.assertEquals(0, streak.streakDeaths())
        org.junit.Assert.assertEquals(0, com.baba.callvault.services.recording.ShizukuNoBinderStreak.count())
        org.junit.Assert.assertNull(com.baba.callvault.integrations.adb.AdbShell.lastReleaseDecisionLine)
        org.junit.Assert.assertTrue("the self-check may run again for the same APK", com.baba.callvault.server.LaunchSelfCheck.isDue("/x/base.apk"))
    }
}
