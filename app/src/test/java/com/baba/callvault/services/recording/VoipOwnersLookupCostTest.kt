package com.baba.callvault.services.recording

import android.Manifest
import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Looper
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val LOOKUP_WAIT_NS = 5_000_000_000L   // a lookup that has not ended after 5 s fails its step, not the whole run

/**
 * BabApps #325 (C178), against the REAL [VoipCallDetector]: the normal-mode watcher asks the recorder host for `dumpsys audio`
 * (the "voip_owners" dump) only when a judge is due, that is a candidate with BOTH a call-voice player and a call-voice recording
 * that reached its confirm. One side live, extra player flips, or a change during a recorded call cost nothing. What is detected
 * and when is unchanged: the same event sequence still starts the call and still writes the always-on lines.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipOwnersLookupCostTest {

    @get:org.junit.Rule
    val judgeState = VoipJudgeStateRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val am get() = context.getSystemService(AudioManager::class.java)
    private val lineUid = 10_321
    private val lineApp = "jp.naver.line.android"
    private val ownersCalls = AtomicInteger(0)
    private val release = java.util.concurrent.CountDownLatch(1)   // opened in tearDown too: a held lookup never outlives its test
    private val held = AtomicBoolean(false)                        // a dump is held on purpose, so awaitLookup does not wait for it
    private var detector: VoipCallDetector? = null
    private var savedReady: ((RecorderConnection.ReadyRecord) -> Unit)? = null

    @Before
    fun setUp() {
        VoipJudgeHistory.forgetForTest()   // the judge history is process-wide: a test starts with none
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
        every { VoipRecordingCoordinator.startFromWorker(any(), any()) } returns VoipRecordingCoordinator.StartResult.STARTED
        shadowOf(context.packageManager).setPackagesForUid(lineUid, lineApp)
        savedReady = RecorderConnection.onDaemonReady
        RecorderConnection.onDaemonReady = null
        RecorderConnection.resetReadyForTest() // a binder delivered with no hook is parked; none may be left for the next test
        ownersCalls.set(0)
        liveCalls.set(0)
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() {
        release.countDown()
        detector?.destroy()
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        RecorderConnection.resetReadyForTest()
        RecorderConnection.onDaemonReady = savedReady
        shadowOf(am).setActivePlaybackConfigurationsFor(emptyList())
        shadowOf(am).setActiveRecordingConfigurations(emptyList(), false)
        unmockkAll()
    }

    private val ownersDump = "  AudioPlaybackConfiguration piid:1 type:android.media.AudioTrack u/pid:$lineUid/4242 state:started " +
        "attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SPEECH flags=0x800\n" +
        "  riid 1; active? true\n" +
        "    rec ... source client=VOICE_COMMUNICATION -- uid:$lineUid -- pack:$lineApp -- session:1\n"

    private fun hostAnswers() = host()

    private val liveCalls = AtomicInteger(0)
    private val liveOk = "v1;cap=10321:VC:false;play=10321;mode=not-read;tel=not-read;filtered=0;ms=3"
    private val liveSdk30 = "v1;cap=unread;play=unread;mode=not-read;tel=not-read;filtered=0;ms=3"

    /** A recorder host with BOTH owners paths stubbed (a relaxed mock would answer the live read with "", an old recorder's stub). */
    private fun host(live: () -> String? = { "" }, dump: () -> String? = { ownersDump }): IRecorderService {
        val service = mockk<IRecorderService>(relaxed = true)
        every { service.voipCallCandidates(any(), any()) } answers { liveCalls.incrementAndGet(); live() }
        every { service.diagnosticDump("voip_owners", any()) } answers { ownersCalls.incrementAndGet(); dump() }
        every { service.asBinder() } returns mockk(relaxed = true)
        RecorderConnection.onBinderReceived(service)
        return service
    }

    /** A dump that lists the player but a NON-voice recording only: the judge's answer is NO_VOICE_RECORDING while the app sees the pair. */
    private val blindDump = ownersDump.replace("source client=VOICE_COMMUNICATION", "source client=MIC")

    private fun voicePlayers(count: Int, firstPiid: Int = 1) {
        shadowOf(am).setActivePlaybackConfigurationsFor(
            List(count) { AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build() },
            false,
        )
        // The platform gives every player its own piid; the judge's signal is keyed on it. The callback is called here, after the piids are in.
        val configs = am.activePlaybackConfigurations
        configs.forEachIndexed { i, config -> org.robolectric.util.ReflectionHelpers.setField(config, "mPlayerIId", firstPiid + i) }
        val trigger = VoipCallDetector::class.java.getDeclaredField("playbackTrigger").apply { isAccessible = true }
        (detector?.let { trigger.get(it) } as? AudioManager.AudioPlaybackCallback)?.onPlaybackConfigChanged(configs)
    }

    private fun voiceRecording(on: Boolean) = shadowOf(am).setActiveRecordingConfigurations(
        if (on) listOf(shadowOf(am).createActiveRecordingConfiguration(1, MediaRecorder.AudioSource.VOICE_COMMUNICATION, lineApp)) else emptyList(),
        true,
    )

    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()

    /** Runs the looper in [stepMs] steps until [done] or [ms] of simulated time; returns the simulated time used. */
    private fun run(ms: Long, stepMs: Long = 250, done: () -> Boolean = { false }): Long {
        var simulated = 0L
        while (!done() && simulated < ms) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            simulated += stepMs
            awaitLookup()
        }
        return simulated
    }

    /**
     * Waits until the lookup thread the step started has finished and its result ran on the looper, so no step depends on thread timing.
     * The detector clears its flag on the looper, so the looper is idled while waiting. A lookup held on purpose ([release]) is left alone.
     */
    private fun awaitLookup() {
        val flag = VoipCallDetector::class.java.getDeclaredField("ownersLookupBusy").apply { isAccessible = true }
            .get(detector ?: return) as AtomicBoolean
        val deadline = System.nanoTime() + LOOKUP_WAIT_NS
        while (flag.get() && !held.get() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.onSpinWait()
        }
    }

    private fun detected() = log().contains("normal-mode app call detected")

    private fun startDetector(): VoipCallDetector {
        am.mode = AudioManager.MODE_NORMAL
        return VoipCallDetector(context).also { detector = it; it.sync() }
    }

    @Test
    fun one_side_live_never_asks_the_host_however_often_the_audio_changes() {
        hostAnswers()
        startDetector()
        for (n in listOf(1, 2, 1, 3, 1)) { voicePlayers(n); run(500) }   // a player alone, its count flipping
        voicePlayers(0)
        for (n in 1..3) { voiceRecording(true); run(300); voiceRecording(false); run(300) }   // a recording alone
        assertEquals(log(), 0, ownersCalls.get())
        assertTrue(log(), !log().contains("normal-mode voice audio"))
    }

    @Test
    fun a_pair_that_reaches_its_confirm_is_looked_up_once_and_starts_the_call_as_before() {
        hostAnswers()
        startDetector()
        voicePlayers(1)
        run(500)
        voiceRecording(true)
        val took = run(30_000) { log().contains("normal-mode app call detected") }
        assertEquals(log(), 1, ownersCalls.get())
        assertTrue(log(), log().contains("normal-mode app call detected"))
        assertTrue("the fast path is unchanged: detected within HOLD_MS + 1 s of the pair (took $took ms)\n${log()}", took <= VoipNormalModePolicy.HOLD_MS + 1_000)
        assertEquals(log(), 1, log().lines().count { it.contains("normal-mode voice audio:") })
    }

    @Test
    fun a_pair_gone_before_its_confirm_is_never_looked_up() {
        hostAnswers()
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(VoipNormalModePolicy.HOLD_MS / 2)
        voiceRecording(false)
        run(5_000)
        assertEquals(log(), 0, ownersCalls.get())
        assertTrue(log(), !log().contains("normal-mode app call detected"))
    }

    @Test
    fun audio_changes_during_a_recorded_call_cost_no_lookup() {
        hostAnswers()
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(30_000) { log().contains("normal-mode app call detected") }
        assertTrue("the call must have started first:\n${log()}", log().contains("normal-mode app call detected"))
        val before = ownersCalls.get()
        for (n in listOf(2, 1, 3, 1)) { voicePlayers(n); run(500) }
        assertEquals(log(), before, ownersCalls.get())
    }

    @Test
    fun host_not_connected_is_said_once_per_episode_while_the_judge_keeps_retrying() {
        // Round 4, R1 row 8b: "HOST_NOT_CONNECTED is not a try (I4a). It is paced by the NONE gap of the slow pacer (10 -> 300 s doubling)".
        // So the judge keeps asking at 2, 12, 32, 72 s ...; a host that arrives with no ready hook is found by that timer.
        startDetector()   // no recorder host connected
        voicePlayers(1); voiceRecording(true)
        run(40_000)
        assertEquals(log(), 1, log().lines().count { it.contains("recorder host not connected") })
        hostAnswers()
        val took = run(60_000) { detected() }
        assertTrue("the judge must keep retrying until a host is there (took $took ms)\n${log()}", detected())
    }

    // ---- BabApps #579: the judge reads the live lists first; the dump is the fallback and is paced ----

    @Test
    fun a_live_read_that_answers_starts_the_call_with_no_dump_inside_the_same_time() {
        host(live = { liveOk }, dump = { "" })   // the dump would be blind: only the live lists can start this call
        startDetector()
        voicePlayers(1); voiceRecording(true)
        val took = run(30_000) { detected() }
        assertTrue(log(), detected())
        assertEquals("no dumpsys audio on the live path", 0, ownersCalls.get())
        assertEquals(1, liveCalls.get())
        assertTrue("detected within HOLD_MS + 1 s (took $took ms)", took <= VoipNormalModePolicy.HOLD_MS + 1_000)
        assertEquals(log(), 1, log().lines().count { it.contains("owners read from live") })
    }

    @Test
    fun a_live_read_the_phone_cannot_make_goes_to_the_dump_once_per_binder_and_says_so_once() {
        host(live = { liveSdk30 }, dump = { if (ownersCalls.get() < 4) blindDump else ownersDump })
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(120_000) { detected() }
        assertTrue(log(), detected())
        assertTrue("the dump answered the later judges: ${ownersCalls.get()}", ownersCalls.get() >= 4)
        assertEquals("the live read is asked once, the binder is remembered as unread", 1, liveCalls.get())
        assertEquals(log(), 1, log().lines().count { it.contains("owners read from") })
        assertEquals(log(), 1, log().lines().count { it.contains("owners read from dump (both_unread)") })
    }

    @Test
    fun twenty_minutes_of_a_dump_that_never_agrees_cost_at_most_15_dumps() {
        host(live = { liveSdk30 }, dump = { blindDump })
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(1_200_000, stepMs = 1_000)
        assertTrue(log(), !detected())
        assertTrue("dumps in 20 minutes: ${ownersCalls.get()}", ownersCalls.get() <= 15)
        assertTrue("it keeps judging, never gives up: ${ownersCalls.get()}", ownersCalls.get() >= 8)
    }

    @Test
    fun an_idle_track_that_starts_with_the_same_counts_is_judged_at_the_dump_floor_not_after_the_backed_off_wait() {
        // Round 4, R1 row 5: on the dump path "the continuation runs the dump at the floor ... bounded by the floor"; a pull obeys the floor
        // (I3/I7), which C2 grows on every dump. The pull still beats the slow wait whenever the floor comes first, and the wait is said.
        val healed = AtomicBoolean(false)
        host(live = { liveSdk30 }, dump = { if (healed.get()) ownersDump else blindDump })
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(400_000, stepMs = 1_000)
        val before = ownersCalls.get()
        val floorWait = maxOf(0L, VoipJudgeHistory.state.dumpFloorAtMs - android.os.SystemClock.elapsedRealtime())
        healed.set(true)                                              // the track starts: the dump now lists it, the counts do not change
        voicePlayers(1, firstPiid = 2)                                // a new track is a new piid
        val took = run(floorWait + 15_000, stepMs = 250) { detected() }
        assertTrue(log(), detected())
        assertTrue("judged at the dump floor, $floorWait ms away (took $took ms, dumps $before -> ${ownersCalls.get()})", took <= floorWait + 1_000)
        assertTrue("the pull and its wait are said:\n${log()}", log().contains("pulled forward (signal)") || log().contains("not due before then"))
    }

    @Test
    fun a_recorder_that_connects_during_the_slow_phase_is_judged_within_two_seconds() {
        RecorderConnection.onDaemonReady = { VoipJudgePull.hostConnected() }   // the part of the app's ready step that matters here
        startDetector()   // no recorder host
        voicePlayers(1); voiceRecording(true)
        // Round 4, R1 row 8b: a missing host is not a try, so there is no fast phase to spend; the judge is on its NONE timer.
        run(60_000)
        assertTrue("the missing host is said: ${log()}", log().contains("recorder host not connected"))
        host(live = { liveOk }, dump = { ownersDump })
        val took = run(10_000, stepMs = 250) { detected() }
        assertTrue(log(), detected())
        assertTrue("judged within 2 s of the binder (took $took ms)", took <= 2_000)
        assertTrue(log(), log().contains("pulled forward (host_back)"))
    }

    @Test
    fun a_recorder_that_connects_while_a_lookup_runs_is_judged_within_two_seconds_of_that_lookup_ending() {
        RecorderConnection.onDaemonReady = { VoipJudgePull.hostConnected() }
        val block = AtomicBoolean(false)
        host(live = { liveSdk30 }, dump = {
            if (block.get()) { held.set(true); release.await(); throw android.os.DeadObjectException() }
            blindDump
        })
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(60_000) { log().contains("not started yet") }
        block.set(true)
        run(30_000) { held.get() }                    // the next slow judge is running now, held inside the old host
        assertTrue("a lookup is running, held inside the old host", held.get())
        host(live = { liveOk }, dump = { ownersDump })                // the new recorder arrives during that lookup
        run(500)
        assertTrue("not judged while the old lookup holds the slot", !detected())
        release.countDown()                                           // the old host finally answers: it threw, its binder was dead
        held.set(false)
        val took = run(10_000, stepMs = 250) { detected() }
        assertTrue(log(), detected())
        assertTrue("judged within 2 s of the lookup ending (took $took ms)", took <= 2_000)
    }

    @Test
    fun a_new_binder_is_asked_the_live_lists_again_even_when_the_old_one_could_not_answer() {
        RecorderConnection.onDaemonReady = { VoipJudgePull.hostConnected() }
        host(live = { liveSdk30 }, dump = { blindDump })
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(60_000) { log().contains("not started yet") }
        val dumpsBefore = ownersCalls.get()
        host(live = { liveOk }, dump = { "" })
        run(5_000) { detected() }
        assertTrue(log(), detected())
        assertEquals("the new host started it from the live lists, with no further dump", dumpsBefore, ownersCalls.get())
        assertTrue(log(), log().contains("owners read from live"))
    }

    @Test
    fun a_failed_dump_backs_off_like_any_other_judge_and_never_stops() {
        host(live = { liveSdk30 }, dump = { null })
        startDetector()
        voicePlayers(1); voiceRecording(true)
        run(600_000, stepMs = 1_000)
        // Round 4, R1 row 6 (one retry of a failed read, then the slow timer) and C2 (every dump grows its gap): dumps at 2, 12, 52, 132,
        // 292 and 592 s, never given up.
        assertTrue("a dump that gives nothing backs off and never stops: ${ownersCalls.get()}", ownersCalls.get() in 5..7)
    }
}
