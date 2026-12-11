/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.media.AudioManager
import android.os.ParcelFileDescriptor
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.ChannelMap
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.health.CapturedCompositeTrace
import com.baba.callvault.data.health.CapturedSources
import com.baba.callvault.server.CallComposite
import com.baba.callvault.server.CompositeDriver
import com.baba.callvault.server.CompositeHolder
import com.baba.callvault.server.DrivenPart
import com.baba.callvault.server.LiveCaptureZeroRun
import com.baba.callvault.server.MixState
import com.baba.callvault.server.ModeRead
import com.baba.callvault.server.OpenResult
import com.baba.callvault.server.OpenedCapture
import com.baba.callvault.server.ProofResult
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.RecorderServiceImpl
import com.baba.callvault.server.SinkHost
import com.baba.callvault.server.SinkSource
import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.TakeoverRecord
import com.baba.callvault.server.TakeoverReply
import com.baba.callvault.server.TakeoverState
import com.baba.callvault.server.TakeoverTimestamp
import com.baba.callvault.services.recording.callswitch.CallSwitchLog
import com.baba.callvault.services.recording.callswitch.SwitchThresholds
import com.baba.callvault.services.recording.callswitch.CompositeTraceLines
import com.baba.callvault.services.recording.callswitch.FarChoice
import com.baba.callvault.services.recording.callswitch.RouteSeams
import com.baba.callvault.services.recording.handoff.BothSidesGate
import com.baba.callvault.services.recording.handoff.CaptureShape
import com.baba.callvault.services.recording.handoff.CountState
import com.baba.callvault.services.recording.handoff.EngineTakeoverHooks
import com.baba.callvault.services.recording.handoff.GateVerdict
import com.baba.callvault.services.recording.handoff.HandoffTakeoverPorts
import com.baba.callvault.services.recording.handoff.RecordingSink
import com.baba.callvault.services.recording.handoff.ShapeReference
import com.baba.callvault.services.recording.handoff.TakeoverResult
import com.baba.callvault.services.recording.handoff.TakeoverSegment
import com.baba.callvault.services.recording.handoff.TakeoverSignal
import com.baba.callvault.services.recording.handoff.TakeoverStreamRelay
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D3 round 4 (BabApps #393): a whole Wi-Fi call, end to end, through the REAL pieces: the real [RecordingForegroundService]'s route (its ports, its orchestrator, the gate listener it
 * wires), the real recorder entry [RecorderServiceImpl] (`switchCallSource`, `takeOverCapture`, `diagnosticDump`) with its real call-source switch, probe, composite, privacy hold and
 * takeover feed, and the app's real takeover segment, relay and both-sides gate. Only the AUDIO is fake: VOICE_CALL's record, the loopback sink and the player list sit under the recorder's
 * [com.baba.callvault.server.RecorderAudioWorld], and time is virtual (the recorder's clock moves with the record's reads; the route's with its ticks), so nothing here asserts a wall-clock time.
 *
 * The call: the user's side (channel 0, by the learned map) has sound all through; VOICE_CALL's far channel is EXACT ZERO from the start, as on a Wi-Fi call whose far side rides the
 * voice-communication path. The mode flips from IN_CALL to IN_COMMUNICATION three seconds in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WifiSwitchEndToEndTest {
    private val rate = 16_000
    private val slotFrames = rate * 20 / 1000
    private val lines = CopyOnWriteArrayList<String>()
    private val notices = CopyOnWriteArrayList<Int>()

    private val uncaught = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        com.baba.callvault.services.recording.handoff.TakeoverSwitch.forceForTest(true) // K1 is OFF in 2.5.2; its code keeps being tested for 2.5.3
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true)
        // A feed thread that dies with an Error (not an Exception) would end its stream with the default reason; the test says so instead of hiding it.
        Thread.setDefaultUncaughtExceptionHandler { t, e -> uncaught += "${t.name}: ${e.javaClass.simpleName}: ${e.message}" }
        LiveCaptureZeroRun.clear()
        // A carrier call is up for the platform (the phone's own Telecom answer; Robolectric has none).
        mockkObject(VoipTelephonyGate)
        every { VoipTelephonyGate.managedCallInProgress(any()) } returns true
    }

    @After fun tearDown() { unmockkAll(); com.baba.callvault.services.recording.handoff.TakeoverSwitch.forceForTest(null) }

    // ---- the fake audio -------------------------------------------------------------------------------------------------------------------------------------

    /** The user's side: a pattern at 3000..3399. The carrier's far side as the sink gives it: a pattern at 2000..2299. VOICE_CALL's own far channel: exact zero. */
    private fun nearSample(i: Int) = (3_000 + i % 400).toShort()
    private fun sinkSample(i: Int) = (2_000 + i % 300).toShort()

    /** The loopback sink the probe opens: a tone (or silence), 20 ms per read, and every read moves the recorder's clock (the probe is the only reader then). */
    private class FakeSink(private val clock: AtomicLong, private val level: Boolean, private val opened: AtomicInteger, private val released: AtomicInteger) : SinkSource {
        init { opened.incrementAndGet() }
        override val sampleRate = 16_000
        override val channels = 1
        override fun read(buf: ShortArray, off: Int, len: Int): Int {
            for (i in 0 until len) buf[off + i] = if (level) (2_000 + i % 300).toShort() else 0
            clock.addAndGet(len * 1000L / sampleRate)
            return len
        }
        override fun timestamp(): Pair<Long, Long>? = null
        override fun stop() {}
        override fun release() { released.incrementAndGet() }
    }

    /** The sink reader's part, played by the record's reads: the two 20 ms slots of each chunk and a clean player read that begins at the chunk's end. Stands in for `cv-sink-read`. */
    private inner class FakeHost(val clock: AtomicLong) : SinkHost {
        @Volatile var composite: CallComposite? = null
        val closes = AtomicInteger()
        override fun open(composite: CallComposite): SwitchCode { this.composite = composite; return SwitchCode.OK }
        override fun close() { closes.incrementAndGet() }
        override fun finalPoll(composite: CallComposite) { composite.onPlayerPoll(Long.MAX_VALUE / 4, listOf(1000)) }
        var chunk = 0
        fun playChunk(startMs: Long) {
            val c = composite ?: return
            for (k in 0 until 2) c.pushSink(startMs + k * 20, ShortArray(slotFrames) { sinkSample(chunk * 640 + k * slotFrames + it) })
            c.onPlayerPoll(startMs + 40, listOf(1000))
            chunk++
        }
    }

    /** VOICE_CALL as a K1 takeover opens it: stereo, 40 ms per read, near on channel 0, far exact zero; after [chunks] reads it waits for the call to end. */
    private inner class ScriptedRecord(val clock: AtomicLong, val host: FakeHost, val chunks: Int) : TakeoverRecord {
        override val audioSessionId = 5
        override val bufferSizeInFrames = 19_200
        private var n = 0
        @Volatile var gone = false
        val callEnded = CountDownLatch(1)
        override fun read(buffer: ByteArray, offset: Int, size: Int): Int {
            if (gone) return -1
            if (n >= chunks) { callEnded.await(60, TimeUnit.SECONDS); return -1 }
            val startMs = clock.get()
            clock.addAndGet(40)
            val frames = rate * 40 / 1000
            for (f in 0 until frames) { put(buffer, offset + f * 4, nearSample(n * frames + f).toInt()); put(buffer, offset + f * 4 + 2, 0) }
            host.playChunk(startMs)
            n++
            return frames * 4
        }
        private fun put(b: ByteArray, at: Int, v: Int) { b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte() }
        override fun timestamp(): TakeoverTimestamp? = null
        override fun stop() {}
        override fun release() { gone = true; callEnded.countDown() }
    }

    // ---- the call's world -------------------------------------------------------------------------------------------------------------------------------------

    private inner class Call(val handoff: Boolean, sinkHasSound: Boolean, chunks: Int = 200) {
        val clock = AtomicLong(10_000)
        var appNow = 0L
        val sinksOpened = AtomicInteger(); val sinksReleased = AtomicInteger()
        val ris = RecorderServiceImpl("/nowhere.apk")
        val host = FakeHost(clock)
        val record = ScriptedRecord(clock, host, chunks)
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        val audio = service.getSystemService(AudioManager::class.java)
        val engine = mockk<AudioRecordingEngine>(relaxed = true)
        lateinit var hooks: com.baba.callvault.services.recording.handoff.TakeoverHooks
        var listener: ((GateVerdict, Boolean) -> Unit)? = null
        val crossed = CopyOnWriteArrayList<String>()
        val relaySaw = CopyOnWriteArrayList<String>()
        val ctlSeen = java.io.ByteArrayOutputStream()

        /** A view of [pfd] whose close does nothing: the segment closes its copy of a write end after the ask, the recorder's own copy (the real one) is closed by the feed. */
        private fun uncloseable(pfd: ParcelFileDescriptor): ParcelFileDescriptor = object : ParcelFileDescriptor(pfd) { override fun close() {} }

        /** The control pipe as the relay reads it, copied (the first bytes), so a failed assertion can say what the recorder wrote. */
        private fun tee(inp: java.io.InputStream) = object : java.io.InputStream() {
            override fun read(): Int = inp.read().also { if (it >= 0) synchronized(ctlSeen) { ctlSeen.write(it) } else relaySaw += "ctl-eof" }
            override fun read(b: ByteArray, off: Int, len: Int): Int = inp.read(b, off, len).also { n -> if (n > 0) synchronized(ctlSeen) { if (ctlSeen.size() < 200) ctlSeen.write(b, off, n) } else if (n < 0) relaySaw += "ctl-eof" }
            override fun available(): Int = inp.available()
            override fun close() = inp.close()
        }
        val k1Started = CountDownLatch(1)
        val k1Result = AtomicReference<TakeoverResult?>(null)
        val signal = TakeoverSignal()
        val recording = RecordingSink()
        val gatePassed = CountDownLatch(1)
        var k1Thread: Thread? = null
        val directToken = 0x4D2L shl 20 or 7L
        private val route: RecordingForegroundService.CarrierRoute

        init {
            AppPreferences(service).setPrivilegedMode(PrivilegedMode.STANDALONE)
            // The phone has learned the user's channel: channel 0 (map "B is the far side").
            com.baba.callvault.services.recording.verdict.ChannelMapCache.write(service, ChannelMap.B_IS_FAR)
            ris.audioWorld.nowMs = { clock.get() }
            ris.audioWorld.boottimeNanos = { clock.get() * 1_000_000L }
            ris.audioWorld.mixState = { MixState.READY }
            ris.audioWorld.playerUids = { listOf(1000) }
            ris.audioWorld.sinkOpen = { FakeSink(clock, sinkHasSound, sinksOpened, sinksReleased) }
            ris.audioWorld.mode = { ModeRead.IN_COMMUNICATION }
            ris.audioWorld.proof = { _, _ -> ProofResult.Proven }
            ris.audioWorld.sinkHost = { host }
            ris.audioWorld.openVoiceCall = { r -> OpenResult(OpenedCapture(record, 2, r), null) }
            mockkObject(RecorderConnection)
            // The app reaches the recorder through this seam; it passes every call to the real recorder entry and keeps what crossed, for a failed assertion to show.
            val seam = mockk<com.baba.callvault.server.IRecorderService>(relaxed = true)
            every { seam.recorderApiLevel() } answers { ris.recorderApiLevel() }
            every { seam.asBinder() } answers { ris.asBinder() }
            every { seam.switchCallSource(any(), any(), any(), any()) } answers {
                val reply = ris.switchCallSource(firstArg(), secondArg(), thirdArg(), arg(3))
                crossed += "${firstArg<String>().substringBefore(';')}/f${arg<Int>(3)} -> " + reply.substringAfter("code=").substringBefore(";d=")
                reply
            }
            every { RecorderConnection.service } returns seam
            every { engine.isLocalFallback } returns false
            every { engine.isHandoffCall } returns handoff
            every { engine.captureSessionId } returns 77L
            every { engine.handoffSessionId } returns 5L
            every { engine.routeGateListener = any() } answers { listener = firstArg() }
            hooks = EngineTakeoverHooks.build(
                service, ris, "voice-call", resilientAvailable = { true }, part1Route = { null },
                onGate = { v, far -> listener?.invoke(v, far); if (!far && v is GateVerdict.Pass) gatePassed.countDown() },
            ) { lines += "takeover: " + it.render() }
            every { engine.routeCallToken } answers { if (handoff) hooks.token else directToken }
            route = service.carrierRoute(
                RecordingServiceState.Active(engine, false, mockk(relaxed = true)), sink = { lines += it.render() }, notice = { notices += it },
                seams = RouteSeams(clock = { appNow }, pause = { ms -> appNow += ms / 5; Thread.sleep(40) }, endSegment = ::startK1),
                poke = {},
            )
            audio.mode = AudioManager.MODE_IN_CALL
            if (handoff) takeoverState().onDelivery() // the recorder's handoff is open: the first delivery of the call
        }

        val orchestrator get() = route.orchestrator
        val ports get() = route.ports

        @Suppress("UNCHECKED_CAST")
        private fun <T> field(owner: Any, name: String): T {
            val f = generateSequence(owner.javaClass as Class<*>?) { it.superclass }.mapNotNull { c -> c.declaredFields.firstOrNull { it.name == name } }.first()
            f.isAccessible = true
            return f.get(owner) as T
        }
        fun takeoverState(): TakeoverState = field(ris, "takeoverState")
        fun holder(): CompositeHolder = field(ris, "compositeHolder")

        /** What the receiver does after the native SEGMENT_END: the takeover segment with the real ports (the app's real relay and gate, a recording the test can read). */
        private fun startK1(source: String): Boolean {
            val real = HandoffTakeoverPorts(
                hooks, recordingWriteFd = -1, targetChannels = 2, targetRate = rate, encoder = { null }, reference = ShapeReference.NONE,
                audioEndNs = { clock.get() * 1_000_000L - 200_000_000L }, register = {}, tail = {}, boottimeNs = { clock.get() * 1_000_000L }, askSourceText = source,
            )
            // The two pipes of a takeover. A JVM test's real pipes do not block (a read before the first write is an immediate EOF), so each pipe is a pair of Java piped streams, and the
            // recorder's feed is told (through the audio world) to write to them in place of the descriptor it was handed. The descriptors are only the tokens that name the pipes.
            val pcm = ParcelFileDescriptor.createPipe(); val ctl = ParcelFileDescriptor.createPipe()
            val pcmIn = java.io.PipedInputStream(1 shl 20); val pcmOutStream = java.io.PipedOutputStream(pcmIn)
            val ctlIn = java.io.PipedInputStream(1 shl 16); val ctlOutStream = java.io.PipedOutputStream(ctlIn)
            ris.audioWorld.outputOf = { pfd -> if (pfd === pcm[1]) pcmOutStream else ctlOutStream }
            val ports = object : TakeoverSegment.Ports by real {
                // A binder transaction hands the recorder its OWN copies of the two write ends, and the segment closes its own right after the ask. In one process the same objects would
                // be closed under the recorder's feed, so the recorder gets the real write ends here and the segment gets throwaway ones to close.
                override fun createPipes(): TakeoverSegment.Pipes = TakeoverSegment.Pipes(pcm[0], uncloseable(pcm[1]), ctl[0], uncloseable(ctl[1]))
                override fun ask(pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor): String? = real.ask(pcm[1], ctl[1])
                override fun newRelay(pcmToken: ParcelFileDescriptor, ctlToken: ParcelFileDescriptor, shape: TakeoverReply, hooks: TakeoverSegment.RelayHooks) =
                    TakeoverStreamRelay(
                        pcmIn, tee(ctlIn), recording, 2, rate,
                        { ch, r -> BothSidesGate(ch, r, CaptureShape.MIXED, System::currentTimeMillis) }, { CountState.COUNT },
                        // gate: the level rule, both sides must have sound (a MIXED reference asks no more); the hooks are the segment's own, seen through a logger for a failed assertion
                        object : TakeoverStreamRelay.Hooks by hooks {
                            override fun onFirst(first: com.baba.callvault.server.TakeoverCtl.Event.First) { relaySaw += "first"; hooks.onFirst(first) }
                            override fun onEnd(end: com.baba.callvault.services.recording.handoff.RelayEnd, streamFrames: Long) { relaySaw += "end:$end@$streamFrames"; hooks.onEnd(end, streamFrames) }
                            override fun onGate(verdict: GateVerdict, gate: BothSidesGate) { relaySaw += "gate:${verdict.javaClass.simpleName}"; hooks.onGate(verdict, gate) }
                        },
                    )
            }
            // The segment's waits are real time: a loaded Mac must not turn a slow first frame into a failure, so the test gives them room (the production bounds are untouched).
            k1Thread = Thread({ k1Result.set(TakeoverSegment(ports, signal, firstWaitMs = 30_000, eofWaitMs = 15_000).run()) }, "e2e-k1").apply { isDaemon = true; start() }
            k1Started.countDown()
            return true
        }

        /** One second of the route's time. [farZeroMs] is how long VOICE_CALL's far has been at exact zero as the app's own meter sees it (before K1 the app is the one capturing). */
        fun tick(farZeroMs: Long? = null) {
            if (farZeroMs != null) feedMeterUpTo(farZeroMs)
            appNow += 1_000
            orchestrator.tick()
        }

        val liveMeter: LiveCaptureZeroRun.Session by lazy { LiveCaptureZeroRun.begin() }

        /**
         * The app's OWN capture meter of a handoff call, built the way production builds it ([CaptureLevelMeter.forLiveRun], which HandoffEncoder and the direct session both call), fed real
         * stereo PCM: the user's side (channel 0) has sound, VOICE_CALL's far channel is exact zero. The runs the route reads come out of the meter, never from a hand-made publish (r5 H2).
         */
        private val appMeter by lazy { com.baba.callvault.server.CaptureLevelMeter.forLiveRun(2, rate, liveMeter) }
        private var meterFedMs = 0L
        private fun feedMeterUpTo(untilMs: Long) {
            val frames = ((untilMs - meterFedMs).coerceAtLeast(0L) * rate / 1000).toInt()
            if (frames == 0) return
            val pcm = ByteArray(frames * 4)
            for (f in 0 until frames) { val v = nearSample(f).toInt(); pcm[f * 4] = v.toByte(); pcm[f * 4 + 1] = (v shr 8).toByte() }
            appMeter.accept(pcm, pcm.size)
            meterFedMs = untilMs
        }

        /** What a failed assertion needs to see: the lines, how the takeover segment ended and what the recorder's takeover trace says. */
        fun why(): String {
            k1Thread?.join(3_000)
            val log = org.robolectric.shadows.ShadowLog.getLogs().filter { it.tag.startsWith("CV:") && it.type >= android.util.Log.INFO }.takeLast(40).joinToString("\n") { "${it.tag}: ${it.msg}" }
            return "$lines | k1=${k1Result.get()} | trace=${ris.diagnosticDump("takeover_trace", null)} | uncaught=$uncaught | relay=$relaySaw ctl=${synchronized(ctlSeen) { ctlSeen.toByteArray().joinToString("") { "%02x".format(it) }.take(200) }} | crossed=${crossed.take(30)} | log=\n$log"
        }

        fun flipToWifiMode() { audio.mode = AudioManager.MODE_IN_COMMUNICATION }

        fun endCallAndFinish(): String? {
            signal.set(TakeoverSignal.STOP)
            record.release()
            ris.stopHandoff()
            k1Thread?.join(30_000)
            val dump = ris.diagnosticDump("composite_trace", null)
            route.finish(dump)
            return dump
        }
    }

    private fun farOf(bytes: ByteArray) = (0 until bytes.size / 4).map { f -> (bytes[4 * f + 2].toInt() and 0xFF or (bytes[4 * f + 3].toInt() shl 8)).toShort() }
    private fun nearOf(bytes: ByteArray) = (0 until bytes.size / 4).map { f -> (bytes[4 * f].toInt() and 0xFF or (bytes[4 * f + 1].toInt() shl 8)).toShort() }

    // ---- the tests ----------------------------------------------------------------------------------------------------------------------------------------------

    @Test(timeout = 120_000)
    fun `a Wi-Fi call whose far side goes to exact zero as the mode flips is probed, taken over onto the sink, passes the both-sides gate, writes its segments and says its summary`() {
        val c = Call(handoff = true, sinkHasSound = true)
        // 1-2 s: IN_CALL, VOICE_CALL's far already at zero; the route learns the call and tells the recorder the user's channel.
        c.tick(1_000); c.tick(2_000)
        assertTrue(lines.toString(), lines.any { it.startsWith("call switch start: gate=true level=") })
        assertTrue(lines.toString(), lines.any { it == "audio mode: IN_CALL epoch=1" })
        assertTrue(lines.toString(), lines.any { it.startsWith("near decision: MAP why=LEARNED_MAP") })
        assertEquals("no switch in IN_CALL mode", 0, lines.count { it.startsWith("route switch") || it.startsWith("probe:") })
        // 3 s: the mode flips and the far has been lost for the trigger time: the probe.
        c.flipToWifiMode()
        c.tick(3_000)
        assertTrue(lines.toString(), lines.any { it == "audio mode: IN_COMMUNICATION epoch=2" })
        assertTrue("the probe heard the carrier's sink: $lines", lines.any { it.startsWith("probe: HEARD") && it.endsWith("count=1") })
        assertEquals("the probe opened the sink and released it", c.sinksOpened.get(), c.sinksReleased.get())
        assertTrue("the probe saw the carrier's own player and said its class, with no uid: $lines", lines.none { it.contains("1000") } && c.ris.diagnosticDump("composite_trace", null)!!.contains("PLAYER_CLASS;SYSTEM"))
        // 4 s: the switch. The recorder has no composite yet (a handoff call), so the route asks the receiver for K1 and the recorder takes the call over.
        c.tick(4_000)
        assertTrue("the receiver was asked to end the segment", c.k1Started.await(5, TimeUnit.SECONDS))
        assertTrue(c.why(), lines.any { it == "route switch: SINK because FAR_LOST_SWITCH used=1" })
        assertEquals(FarChoice.SINK, c.orchestrator.state.far)
        assertTrue("the recorder says its far source is the sink", c.ris.switchCallSource("SINK;near=0", c.hooks.token, 9_000, 1).contains("far=SINK"))
        // The both-sides gate, the app's real one over the recorder's real stream, passes.
        assertTrue("the gate passed within 30 s of real time", c.gatePassed.await(30, TimeUnit.SECONDS))
        c.tick(); c.tick()
        assertEquals("nothing went back: the sink stays the far source", FarChoice.SINK, c.orchestrator.state.far)
        val dump = c.endCallAndFinish()
        assertTrue(c.k1Result.get().toString(), c.k1Result.get() is TakeoverResult.Stopped)
        // What was written: the user's side untouched, the far side from the sink (never VOICE_CALL's zeros) once the first gap is over.
        val written = c.recording.snapshot()
        assertTrue("the recording has audio: ${written.size}", written.size > 4 * rate)
        val near = nearOf(written); val far = farOf(written)
        assertTrue("near is the user's pattern (or the first gap's zeros)", near.all { it == 0.toShort() || it in 3_000..3_399 })
        assertTrue("far is the sink's pattern (or the first gap's zeros), nothing else", far.all { it == 0.toShort() || it in 2_000..2_299 })
        assertTrue("far carries the sink for most of the stream", far.count { it != 0.toShort() } > far.size / 2)
        // The tester's lines, each from its real caller.
        val said = lines.toList()
        fun has(prefix: String) = said.any { it.startsWith(prefix) }
        assertTrue("the K1 switch says its proof and that the gate is pending: $said", said.any { it.startsWith("switch result: SINK") && it.contains("proof=PROVEN") && it.contains("gate=PENDING") })
        assertTrue("the takeover's own gate line says PASS: $said", said.any { it.startsWith("takeover:") && it.contains("PASS") })
        assertTrue("levels at the start: $said", has("vc levels: START ch0 peak="))
        assertTrue("the far player class: $said", said.any { it.startsWith("far player class: SYSTEM") })
        assertTrue("the composite's offset: $said", has("composite offset: near=VC_CH0 far=SINK"))
        assertTrue("no timestamp from the record: $said", said.contains("stream timestamp unavailable: pairing untrusted"))
        assertEquals("two spans", 2, said.count { it.startsWith("source span:") })
        assertTrue(said.toString(), said.any { it.startsWith("source span: far=SINK near=VC_CH0 basis=MAP") })
        assertTrue(said.toString(), said.any { it.startsWith("span verdict: OK") })
        val summary = said.last { it.startsWith("call switch summary:") }
        assertTrue(summary, summary.contains("segments=2 swaps=1 probes=1 failures=0") && summary.contains("shape=SEPARATED verdict=OK gate=PASS"))
        assertEquals("the details file gets both spans", 2, CapturedSources.take(77L).size)
        assertTrue("nothing declared, no notice: $notices", notices.isEmpty())
        assertNotNull(dump)
        assertEquals("the sink the probe opened was released, and the composite's host was closed", c.sinksOpened.get(), c.sinksReleased.get())
        assertTrue(c.host.closes.get() >= 1)
    }

    @Test(timeout = 120_000)
    fun `a far-only gate that fails after the swap goes through the service's listener to the route, which sends the far side back to VOICE_CALL in the recorder and bars the forward switch`() {
        val c = Call(handoff = true, sinkHasSound = true)
        c.tick(1_000); c.tick(2_000); c.flipToWifiMode(); c.tick(3_000); c.tick(4_000)
        assertTrue("the receiver was asked to end the segment", c.k1Started.await(5, TimeUnit.SECONDS))
        assertTrue(c.why(), c.gatePassed.await(30, TimeUnit.SECONDS))
        assertEquals(FarChoice.SINK, c.orchestrator.state.far)
        // The takeover's relay tells the engine's listener what the far-only gate says; the real service wired that listener to the route.
        assertNotNull("the service wired the engine's gate listener", c.listener)
        c.listener!!.invoke(GateVerdict.Fail(com.baba.callvault.services.recording.handoff.GateFail.SIDES_ZERO, 1), true)
        c.tick()
        assertEquals("the route took the far side back", FarChoice.VC_FAR, c.orchestrator.state.far)
        assertTrue("the recorder's composite agrees", c.ris.switchCallSource("VC_FAR;near=0", c.hooks.token, 9_100, 1).contains("far=VC_FAR"))
        assertEquals("forward is barred while the mode stays the same", 2, c.orchestrator.state.forwardBarredEpoch)
        repeat(12) { c.tick(); c.appNow += 2_000 }
        assertEquals("no second forward switch in this mode", 1, lines.count { it.startsWith("route switch: SINK") })
        c.endCallAndFinish()
        // The summary names the LAST gate result the takeover told: the far-only fail. Two swaps (forward, then back), three spans, and the call itself was never declared failed.
        val summary = lines.last { it.startsWith("call switch summary:") }
        assertTrue(summary, summary.contains("segments=3 swaps=2 probes=2 failures=0") && summary.contains("gate=FAIL"))
        assertEquals(lines.toString(), 3, lines.count { it.startsWith("source span:") })
    }

    @Test(timeout = 120_000)
    fun `a Wi-Fi call with no far side anywhere is declared loudly, the sink is closed first, and the recording is not ended`() {
        val c = Call(handoff = true, sinkHasSound = false)
        c.tick(1_000); c.tick(2_000)
        c.flipToWifiMode()
        var far = 3_000L
        repeat(26) { c.tick(far); far += 1_000 }
        assertTrue("the probe heard nothing: $lines", lines.any { it.startsWith("probe: SILENT") })
        val failed = lines.filter { it.startsWith("route failed") }
        assertEquals(lines.toString(), 1, failed.size)
        assertTrue(failed[0], failed[0].startsWith("route failed reason=LOST_SIDE_NO_ROUTE cause=PROBE_SILENT") && failed[0].endsWith("switches=0"))
        assertEquals("the loud notice, once", listOf(com.baba.callvault.R.string.wifi_call_one_sided), notices.toList())
        assertTrue("no switch was ever made: $lines", lines.none { it.startsWith("route switch") })
        assertEquals("no takeover was asked for", 0, if (c.k1Started.await(10, TimeUnit.MILLISECONDS)) 1 else 0)
        assertEquals("every sink the call opened was released", c.sinksOpened.get(), c.sinksReleased.get())
        // The capture itself is not the route's to stop: nothing here released or stopped the engine.
        verify(exactly = 0) { c.engine.release(any()) }
        c.endCallAndFinish()
        val summary = lines.last { it.startsWith("call switch summary:") }
        // r5 H3: a silent probe is asked again after a back-off (up to MAX_PROBES), so the count is more than one; it used to pin the one-probe-forever bug.
        val probes = Regex("probes=(\\d+)").find(summary)!!.groupValues[1].toInt()
        assertTrue(summary, probes in 2..SwitchThresholds.MAX_PROBES && summary.contains("segments=1 swaps=0") && summary.contains("failures=1") && summary.contains("verdict=FAILED"))
        assertTrue("no spans for a call that never switched", CapturedSources.take(77L).isEmpty() && lines.none { it.startsWith("source span") })
    }

    @Test(timeout = 120_000)
    fun `a direct call binds its own token, opens the candidate and selects the sink in the composite it was born with, and a foreign token is refused`() {
        val c = Call(handoff = false, sinkHasSound = true)
        // The direct capture's composite, built as the recorder builds it for a stereo VOICE_CALL capture, in the holder switchCallSource talks to.
        val factory: (Int, LiveCaptureZeroRun.Session) -> CallComposite = run {
            val f = RecorderServiceImpl::class.java.getDeclaredField("directCompositeFactory"); f.isAccessible = true
            @Suppress("UNCHECKED_CAST") (f.get(c.ris) as (Int, LiveCaptureZeroRun.Session) -> CallComposite)
        }
        val composite = factory(rate, LiveCaptureZeroRun.begin())
        c.holder().set(composite)
        c.host.composite = null // the sink host opens when the candidate does
        val driver = CompositeDriver(composite, rate) { c.clock.get() * 1_000_000L }
        val parts = ArrayList<DrivenPart>()
        val chunk = ByteArray(rate * 40 / 1000 * 4)
        var sample = 0
        fun vcSeconds(s: Int) {
            repeat(25 * s) {
                val startMs = c.clock.get()
                c.clock.addAndGet(40)
                for (f in 0 until rate * 40 / 1000) { val v = nearSample(sample++).toInt(); chunk[4 * f] = v.toByte(); chunk[4 * f + 1] = (v shr 8).toByte(); chunk[4 * f + 2] = 0; chunk[4 * f + 3] = 0 }
                c.host.playChunk(startMs)
                parts += driver.push(chunk, chunk.size)
            }
        }
        vcSeconds(1); c.tick(); vcSeconds(1); c.tick() // IN_CALL: told the user's channel, nothing else
        assertEquals("nothing is probed or switched in IN_CALL mode", 0, lines.count { it.startsWith("probe:") || it.startsWith("route switch") })
        c.flipToWifiMode()
        // The composite counts VOICE_CALL's far at zero from the moment it was told the user's channel; a few seconds later the probe, then the switch.
        var guard = 0
        while (lines.none { it.startsWith("probe: HEARD") } && guard++ < 12) { vcSeconds(1); c.tick() }
        assertTrue(lines.toString(), lines.any { it.startsWith("probe: HEARD") })
        guard = 0
        while (lines.none { it.startsWith("route switch") } && guard++ < 6) { vcSeconds(1); c.tick() } // the switch: candidate open, then select
        assertTrue(lines.toString(), lines.any { it == "route switch: SINK because FAR_LOST_SWITCH used=1" })
        assertTrue("a direct switch is not a takeover and needs no proof or gate: $lines", lines.any { it.startsWith("switch result: SINK") && it.contains("proof=NOT_NEEDED") && it.contains("gate=NOT_RUN") })
        assertEquals("the recorder's composite now has the sink as its far source", com.baba.callvault.server.FarSrc.SINK, composite.far())
        assertEquals("no K1 in a direct call", 0, if (c.k1Started.await(10, TimeUnit.MILLISECONDS)) 1 else 0)
        // Another call's token is a stale call to the recorder, and changes nothing.
        assertTrue(c.ris.switchCallSource("VC_FAR;near=0", 0x999L, 9_001, 0).contains("code=REFUSED_STALE_CALL"))
        assertEquals(com.baba.callvault.server.FarSrc.SINK, composite.far())
        vcSeconds(3)
        parts += driver.finish()
        val pcm = parts.filterIsInstance<DrivenPart.Pcm>().flatMap { p -> farAndNear(p.bytes) }
        val swaps = parts.filterIsInstance<DrivenPart.Swap>()
        assertEquals(listOf(com.baba.callvault.server.FarSrc.SINK), swaps.map { it.far })
        assertTrue("the user's side is untouched in every frame", pcm.all { it.first in 3_000..3_399 })
        assertTrue("the far side is zero before the swap and the sink's after it, never anything else", pcm.all { it.second == 0 || it.second in 2_000..2_299 })
        assertTrue("and the sink's far did arrive", pcm.count { it.second != 0 } > 25 * 40)
        val dump = c.ris.diagnosticDump("composite_trace", null)!!
        assertTrue("the far shift is said as not applied and not measured, once the sink is selected: $dump", dump.contains("K2_SHIFT;NONE;0;0"))
        assertTrue("the user's channel levels were told at the start: $dump", dump.contains("LEVELS;START"))
        c.record.release()
        composite.closeCandidate()
    }

    private fun farAndNear(b: ByteArray): List<Pair<Int, Int>> = (0 until b.size / 4).map { f ->
        val n = (b[4 * f].toInt() and 0xFF) or (b[4 * f + 1].toInt() shl 8)
        val fa = (b[4 * f + 2].toInt() and 0xFF) or (b[4 * f + 3].toInt() shl 8)
        n to fa
    }
}
