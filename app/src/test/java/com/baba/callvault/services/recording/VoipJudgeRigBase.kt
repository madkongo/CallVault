/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import org.junit.Assert.assertTrue
import android.Manifest
import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

private const val RIG_LOOKUP_WAIT_NS = 5_000_000_000L   // a lookup that has not ended after 5 s of real time fails its step, not the whole run

/**
 * The real [VoipCallDetector] on a Robolectric looper with a fake recorder host, for BabApps #579 round 3. The test classes that extend it
 * set the audio the way the platform reports it: a player has a piid (the signal is keyed on it), a recording has a session.
 * Time is the looper's: a lookup held on purpose ([dumpTakes]) lasts that much SIMULATED time, so a 21 s dump costs no real seconds.
 */
abstract class VoipJudgeRigBase {

    @get:org.junit.Rule
    val judgeState = VoipJudgeStateRule()

    protected val context: Context = ApplicationProvider.getApplicationContext()
    protected val app: Application = ApplicationProvider.getApplicationContext()
    protected val am: AudioManager get() = context.getSystemService(AudioManager::class.java)
    protected val lineUid = 10_321
    protected val lineApp = "jp.naver.line.android"
    protected val otherUid = 10_400
    protected val otherApp = "com.example.voiceroom"
    protected val dumpCalls = AtomicInteger(0)
    protected val liveCalls = AtomicInteger(0)
    protected val startsHeld = AtomicInteger(0)
    protected val release = CountDownLatch(1)          // opened in tearDown: a held lookup never outlives its test
    protected val held = AtomicBoolean(false)          // a lookup is held on purpose, so awaitLookup does not wait for it
    /** When the held lookup ends in simulated time: from then on a step waits for it, so its end is seen in the step it falls in. */
    private val heldUntil = java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE)
    protected var detector: VoipCallDetector? = null
    private var savedReady: ((RecorderConnection.ReadyRecord) -> Unit)? = null

    @Before
    fun rigSetUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val prefs = AppPreferences(context)
        prefs.setRecordingState(RecordingState.ACTIVE)
        prefs.setPrivilegedMode(PrivilegedMode.STANDALONE)
        prefs.setVoipRecordingEnabled(true)
        prefs.setVoipAutoStartEnabled(true)
        java.io.File(context.filesDir, "usb_debugging_events.txt").delete()
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.mayStartNow(any()) } returns true
        mockkObject(VoipIdentityReader)
        every { VoipIdentityReader.read(any(), any(), any(), any(), any()) } returns CallAppIdentity.UNKNOWN_VERDICT
        mockkObject(VoipRecordingCoordinator)
        every { VoipRecordingCoordinator.startFromWorker(any(), any()) } answers { startsHeld.incrementAndGet(); VoipRecordingCoordinator.StartResult.STARTED }
        shadowOf(context.packageManager).setPackagesForUid(lineUid, lineApp)
        shadowOf(context.packageManager).setPackagesForUid(otherUid, otherApp)
        savedReady = RecorderConnection.onDaemonReady
        RecorderConnection.onDaemonReady = null
        dumpCalls.set(0)
        liveCalls.set(0)
        startsHeld.set(0)
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        VoipJudgeHistory.forgetForTest()
    }

    @After
    fun rigTearDown() {
        release.countDown()
        detector?.destroy()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        RecorderConnection.onDaemonReady = savedReady
        shadowOf(am).setActivePlaybackConfigurationsFor(emptyList())
        shadowOf(am).setActiveRecordingConfigurations(emptyList(), false)
        VoipJudgeHistory.forgetForTest()
        unmockkAll()
    }

    protected val lineLive = "v1;cap=$lineUid:VC:false;play=$lineUid;mode=not-read;tel=not-read;filtered=0;ms=3"
    /** The live lists with the app's recording but its player left out as excluded: NO_VOICE_PLAYER while the app itself sees the pair. */
    protected val lineRecordingOnly = "v1;cap=$lineUid:VC:false;play=empty;mode=not-read;tel=not-read;filtered=1;ms=3"
    /** Another app's voice room: a pair of an owner that is not a calling app (NOT_ON_ALLOW_LIST, final). */
    protected val otherLive = "v1;cap=$otherUid:VC:false;play=$otherUid;mode=not-read;tel=not-read;filtered=0;ms=3"
    protected val bothLive = "v1;cap=$otherUid:VC:false,$lineUid:VC:false;play=$otherUid,$lineUid;mode=not-read;tel=not-read;filtered=0;ms=3"
    protected val oldRecorderLive = "v1;cap=unread;play=unread;mode=not-read;tel=not-read;filtered=0;ms=3"
    protected val lineDump = "  AudioPlaybackConfiguration piid:1 type:android.media.AudioTrack u/pid:$lineUid/4242 state:started " +
        "attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0x800\n" +
        "  riid 1; active? true\n" +
        "    rec ... source client=VOICE_COMMUNICATION -- uid:$lineUid -- pack:$lineApp -- session:1\n"
    protected val blindDump = lineDump.replace("source client=VOICE_COMMUNICATION", "source client=MIC")

    /** A recorder host with both owners paths stubbed. [live] "" is an old recorder's answer. */
    protected fun host(live: () -> String? = { "" }, dump: () -> String? = { lineDump }): IRecorderService {
        val service = mockk<IRecorderService>(relaxed = true)
        every { service.voipCallCandidates(any(), any()) } answers { liveCalls.incrementAndGet(); live() }
        every { service.diagnosticDump("voip_owners", any()) } answers { dumpCalls.incrementAndGet(); dump() }
        every { service.asBinder() } returns android.os.Binder()
        RecorderConnection.onBinderReceived(service)
        return service
    }

    /**
     * A dump that lasts [ms] of simulated time and then answers [answer] (null: the host's own cap gave nothing). Held on purpose, so the
     * test does not wait for it in real time.
     */
    protected fun dumpTakes(ms: Long, answer: () -> String?): () -> String? = {
        val start = SystemClock.elapsedRealtime()
        heldUntil.set(start + ms)
        held.set(true)
        val deadline = System.nanoTime() + RIG_LOOKUP_WAIT_NS
        while (SystemClock.elapsedRealtime() - start < ms && release.count > 0 && System.nanoTime() < deadline) Thread.sleep(1)
        val a = answer()
        heldUntil.set(Long.MAX_VALUE)
        held.set(false)
        a
    }

    protected val lookups: Int get() = liveCalls.get() + dumpCalls.get()

    /** The platform's list: [piids] call-voice players, plus one notification player (the emulator's own on A14+) when [withNotification]. */
    protected fun players(vararg piids: Int, withNotification: Boolean = false) {
        val vc = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val note = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        val attrs = piids.map { vc } + if (withNotification) listOf(note) else emptyList()
        shadowOf(am).setActivePlaybackConfigurationsFor(attrs, false)
        val configs = am.activePlaybackConfigurations
        configs.forEachIndexed { i, config -> ReflectionHelpers.setField(config, "mPlayerIId", if (i < piids.size) piids[i] else 900 + i) }
        // The piids are in before the detector reads the list: its callback is called here, not by the shadow.
        val trigger = VoipCallDetector::class.java.getDeclaredField("playbackTrigger").apply { isAccessible = true }
        (detector?.let { trigger.get(it) } as? AudioManager.AudioPlaybackCallback)?.onPlaybackConfigChanged(configs)
    }

    /** The platform's recording list: one call-voice recording per session. */
    protected fun recordings(vararg sessions: Int) = shadowOf(am).setActiveRecordingConfigurations(
        sessions.map { shadowOf(am).createActiveRecordingConfiguration(it, MediaRecorder.AudioSource.VOICE_COMMUNICATION, lineApp) },
        true,
    )

    /** The always-on log as written: the writer is asynchronous, so what the main thread logged is written first. */
    protected fun log(): String {
        com.baba.callvault.system.diagnostics.AlwaysOnWriter.drainForTest()
        return UsbDebuggingEvents.readForReport(context).orEmpty()
    }

    /** What a failed assertion should show: the always-on log and the judge's own state. */
    protected fun diag(): String = "${log()}\nsig=${VoipJudgeHistory.state.sig.value} seq=${VoipJudgeHistory.state.sigSeq}"

    /** A dump that does not answer until the test ends, and does not give up when it is interrupted (a binder call cannot be). */
    protected fun dumpHangs(): () -> String? = {
        while (release.count > 0) try { release.await() } catch (_: InterruptedException) { /* a binder call is not interruptible */ }
        null
    }

    protected fun modern(live: () -> String, dump: () -> String? = { lineDump }, tel: (Int) -> String = { "" }): IRecorderService {
        val service = host(dump = dump)
        every { service.recorderApiLevel() } returns 6
        every { service.voipJudgeRead(any()) } answers {
            val flags = firstArg<Int>()
            if (flags and 1 != 0) tel(flags) else {
                liveCalls.incrementAndGet()
                live()
            }
        }
        return service
    }

    protected fun pair(id: Int = 1) { players(id); recordings(id) }

    protected fun expectStart(limit: Long) {
        val elapsed = run(limit, 100) { detected() }
        assertTrue("detection after $elapsed ms, limit $limit\n${diag()}", detected() && elapsed <= limit)
    }

    protected var priorDetections = 0
    protected fun detected() = log().lineSequence().count { "normal-mode app call detected" in it } > priorDetections

    protected fun now(): Long = SystemClock.elapsedRealtime()

    /** Runs the looper in [stepMs] steps until [done] or [ms] of simulated time; returns the simulated time used. */
    protected fun run(ms: Long, stepMs: Long = 250, each: () -> Unit = {}, done: () -> Boolean = { false }): Long {
        var simulated = 0L
        while (!done() && simulated < ms) {
            each()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            simulated += stepMs
            awaitLookup()
        }
        return simulated
    }

    /**
     * Waits until the lookup thread the step started has finished and its result ran on the looper. A lookup held on purpose is left alone
     * until its simulated end has passed; then the step waits for it too, so simulated time never runs ahead of a held lookup that is over
     * (round 4: without this the end of a held read was seen up to seconds late, the LOOKUP_BUSY "tail").
     */
    private fun awaitLookup() {
        val active = detector ?: return
        val deadline = System.nanoTime() + RIG_LOOKUP_WAIT_NS
        while (active.ownersReadRunning && (!held.get() || now() >= heldUntil.get()) && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.onSpinWait()
        }
    }

    protected fun startDetector(): VoipCallDetector {
        am.mode = AudioManager.MODE_NORMAL
        return VoipCallDetector(context).also { detector = it; it.sync() }
    }
}
