/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import android.os.HandlerThread
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.services.recording.handoff.AudioHandoffNative
import com.baba.callvault.services.recording.handoff.HandoffSource
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * The privileged recorder itself: everything the app can ask a shell-uid process to do.
 *
 * **Deliberately separate from who started it.** Two things can host this class:
 *
 *  - [RecorderServer] — our own `app_process` daemon, launched over the embedded ADB shell.
 *  - [RecorderUserService] — the Shizuku path. Shizuku instantiates that subclass directly in a
 *    shell-uid process it owns (see `docs/dev-notes/2026-08-24-shizuku-support-plan.md`).
 *
 * Both hosts run as **shell, uid 2000**, so everything below behaves identically under either. Keeping
 * one implementation is the whole point: two would drift, and audio capture drift is the kind that is
 * invisible until someone plays back a call and hears only one side.
 *
 * All state lives here rather than in the host, so a second host cannot accidentally share or reset it.
 *
 * @param apkPath the daemon's own APK (`applicationInfo.sourceDir`), needed to extract scrcpy and to
 *   load `libaudiohandoff.so` from inside the APK.
 */
@Keep
open class RecorderServiceImpl(private val apkPath: String) : CallWatchSlots() {

    /**
     * Who may call this recorder (W3-G13 §3.2). The app id is learned from a delivery proven ours, from the Shizuku host's Context, or per
     * caller through the system PackageManager ([systemPackagesForUid]); until then an unreadable answer serves our app.
     */
    internal val clientPolicy = RecorderClientPolicy(com.baba.callvault.BuildConfig.APPLICATION_ID, ::systemPackagesForUid)

    /** The packages a uid owns, through the system's IPackageManager binder, never an ActivityThread (null when unreadable). A Shizuku host with a Context overrides it. */
    protected open fun systemPackagesForUid(uid: Int): Array<String>? = SystemPackageReads.packagesForUid(uid)

    /** Guards single-session recording (binder threads + worker may race). */
    private val recordingActive = AtomicBoolean(false)

    /** Numbers each capture for its finish line, so the app never reads another capture's (BabApps #432). */
    private val finishIds = java.util.concurrent.atomic.AtomicLong(0L)

    /** When a stop still running has passed its budget (BabApps #432, #256); checked on binder entries, no thread of its own. */
    private val stopDeadline = com.baba.callvault.server.encoder.StopDeadline(com.baba.callvault.server.encoder.StopBudget.STOP_AWAIT_MS)

    /**
     * A stop that is still running past [com.baba.callvault.server.encoder.StopBudget.STOP_AWAIT_MS] is wedged (a scrcpy child
     * mid-flush blocking a join): the worker is interrupted so the next recording is not held behind it. Called on the binder
     * entries the app uses after a stop (its late poll asks every 500 ms) and on the next start.
     */
    private fun interruptIfOverdue() {
        if (!stopDeadline.overdue(android.os.SystemClock.elapsedRealtime())) return
        AppLogger.w(TAG, "stopRecording teardown exceeded ${com.baba.callvault.server.encoder.StopBudget.STOP_AWAIT_MS}ms; interrupting worker")
        runCatching { worker.interrupt() }
    }

    /**
     * Set by [setEncodeStereo] just before a start and taken by that start (#74). One-shot so a call the
     * app did not ask about records mono — the default it has always had.
     */
    private val encodeStereoNext = AtomicBoolean(false)

    /** The active session, owned by the worker thread; null between recordings. */
    @Volatile private var session: RecordingSession? = null

    /**
     * Speaker turns from the last finished recording, retained because the app asks for them after
     * [stopRecording] has already discarded the session.
     */
    private val speakerTurnsHold = SpeakerTurnsHold()

    /**
     * Which capture path the last carrier call took (review C131), the first line of what [captureDiagnostics] answers.
     * Written and read on the worker thread only.
     */
    private var captureRoute: String = ""

    /**
     * The route line of a start that failed on EVERY path for a reason the app must be told (W3-G13 §4.2: the root scrcpy fallback was
     * refused), answered beside the FAILED finish line. Empty for any other failed start. Written and read on the worker thread only.
     */
    private var failedStartRoute: String = ""
    /** What [captureDiagnostics] answers: the last capture's health, or why the last app-call start failed. */
    private val captureHealth = CaptureDiagnosticsSlot()

    /** Why the last app-call start attempt was refused (G03 §5.1), apart from the diagnostics slot (Kotlin M1). */
    private val startRefusals = StartRefusals()

    /**
     * The VoIP session: paused through it, and kept afterwards so the app can ask whether the far party was audible.
     * A pause that arrives while the session is still being built is queued, not dropped (review C49).
     */
    private val voipSlot = VoipSessionSlot<VoipCaptureSession> { s, paused -> s.setPaused(paused) }
    private val lastVoipSession: VoipCaptureSession? get() = voipSlot.current

    /**
     * Serialises scrcpy launch/teardown OFF the binder thread (binder transactions must NOT block on
     * a multi-second scrcpy launch / 2s stop grace). Mirrors the engine's dedicated IO scope.
     */
    private val worker = HandlerThread("recorder-worker").apply { start() }
    private val workerHandler = android.os.Handler(worker.looper)

    /** Shizuku mode's Wi-Fi join watch (review N15); idle, with no thread, until the app arms it. */
    private val wifiJoin = WifiJoinHost(RecorderBinderProvider.AUTHORITY)
    private val approvalCalls = RecorderApprovalCalls()
    private val wifiTrustOps = WifiTrustOps()

    init {
        // Which package this process presents to the audio stack differs between hosts. AudioFlinger authorises a capture against (uid, package): our daemon
        // has no ActivityThread, so uid 2000 resolves to "com.android.shell" (as AudioService's recording log shows); a host with an ActivityThread for OUR
        // package presents "com.baba.callvault" under uid 2000, a pairing no app owns.
        AppLogger.i(TAG, "recorder host: ${AudioAttribution.describe()}")
        // Pre-warm the codec list once, on the worker, so the first call after a boot does not pay for it (BabApps #432, #327); the start's order is unchanged.
        postJob { com.baba.callvault.server.encoder.EncoderPrewarm.run() }
        // The recorder keeps watching Wireless debugging while the app is dead (BabApps #454).
        RecorderWdWatchHost.start()
        // #522: a uid 2000 left on the accessibility-uid list by a daemon that died mid-call comes off now (ours only), before any call starts: the worker runs jobs in order.
        postJob { val own = android.os.Process.myUid(); A11yHold.cleanStale(marker = A11yMarkerFile, shellCaptureLive = { VoipCallCandidatesReads.liveCaptures(OtherCaptures.READ_CAP_MS)?.any { it.uid == own } }, ownUid = own) }
    }

    /**
     * Routes Shizuku's out-of-band destroy to the same teardown [destroy] does. Shizuku transacts [SHIZUKU_DESTROY_TRANSACTION] straight at the binder, so it
     * is handled here, not declared in the AIDL: our transaction ids are positional and an insertion would renumber them for a daemon the previous version left running.
     */
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == SHIZUKU_DESTROY_TRANSACTION) {
            AppLogger.i(TAG, "Shizuku asked this user service to stop")
            destroy()
            return true
        }
        // W3-G13 §3.2: only our app (or root) may use the AIDL methods; a refusal is a SecurityException the app reads, never a silent drop.
        // System codes (interface, dump, shell command) pass as before.
        if (RecorderTransactionRange.isAidl(code)) {
            when (clientPolicy.decide(android.os.Binder.getCallingUid(), servesOnTimeout = code == IRecorderService.Stub.TRANSACTION_stopRecording)) {
                RecorderClientPolicy.Decision.DISPATCH -> Unit
                RecorderClientPolicy.Decision.NOT_CALLVAULT -> {
                    SecurityLast.noteRefusedTransaction()
                    throw SecurityException(RecorderClientPolicy.REFUSED_MESSAGE)
                }
                RecorderClientPolicy.Decision.TIMED_OUT -> {
                    SecurityLast.noteTimedOutTransaction()
                    throw SecurityException(RecorderClientPolicy.TIMED_OUT_MESSAGE)
                }
            }
        }
        // Any call from the app proves it holds this binder (the re-delivery after its death can stop asking).
        AppStartBinderSender.noteClientCall()
        return super.onTransact(code, data, reply, flags)
    }

    /** Posts [job] to the worker with a clean interrupt flag, so one stop's interrupt cannot reach the next job (review C171). */
    private fun postJob(job: () -> Unit) {
        workerHandler.post(InterruptSafeJob.wrap(job))
    }

    override fun startRecording(source: String?, codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?) { appStarted(startRecordingWith(source, codec, bitRate, outFd, null)) }

    /** G02-E §2c: [startRecording] with the AAC journal fd. Chosen by the app before the start (never a retry). */
    override fun startRecording2(source: String?, codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?) { appStarted(startRecordingWith(source, codec, bitRate, outFd, journalFd)) }

    /** Review H2 (r4 M4): an app start that won the latch tells the call watch the call is the app's, on every app start path. */
    private fun appStarted(finishId: Long?) { if (finishId != null) { watchClaimed = false; watchSafe(Unit) { callWatch.onAppSession() } } } // N3: the latch is the app's

    /** G02-E §2c: [startVoipRecording] with the AAC journal fd. A false is a real refusal, as from [startVoipRecording]. */
    override fun startVoipRecording2(codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?): Boolean =
        startVoipRecordingWith(codec, bitRate, outFd, journalFd)

    /** G02-E §2c: this recorder knows the `…2` start methods. An older recorder answers 0 (unknown transaction, empty reply). */
    override fun recorderApiLevel(): Int = RECORDER_API_LEVEL

    /** The journal sink over the received fd, or None. Owning: closing the sink closes the fd once. Never throws. */
    private fun journalSink(journalFd: ParcelFileDescriptor?): com.baba.callvault.media.journal.JournalSink {
        if (journalFd == null) return com.baba.callvault.media.journal.JournalSink.None
        return runCatching {
            com.baba.callvault.media.journal.StreamJournalSink(ParcelFileDescriptor.AutoCloseOutputStream(journalFd), android.os.SystemClock::elapsedRealtime) { line ->
                AppLogger.w(TAG, line.render())
            }
        }.getOrElse { runCatching { journalFd.close() }; com.baba.callvault.media.journal.JournalSink.None }
    }

    private fun startRecordingWith(
        source: String?,
        codec: String?,
        bitRate: Int,
        outFd: ParcelFileDescriptor?,
        journalFd: ParcelFileDescriptor?,
        /** The call watch's start (review H4): told once, from the worker, whether the posted start ran. Null for the app's starts. */
        onResult: com.baba.callvault.server.callwatch.StartResult? = null,
    ): Long? {
        val journal = journalSink(journalFd)
        interruptIfOverdue() // a previous stop wedged past its budget must not hold this call's start behind it
        // Taken first, so even a start that is refused below leaves no stereo request behind.
        val stereo = consumeEncodeStereo()
        if (outFd == null || source == null || codec == null) {
            AppLogger.e(TAG, "startRecording: null arg (source=$source codec=$codec fd=${outFd != null})")
            journal.close()
            return null
        }
        // Reject if already recording; only the winner of the CAS proceeds.
        if (!RecordingLatch.claim(captureGate, recordingActive, takeoverState)) {
            AppLogger.w(TAG, "startRecording ignored: already recording")
            journal.close()
            return null
        }
        AppStartBinderSender.noteOwnerCall() // only a start that won the latch owns the session (see ClientSignals)
        AppStartBinderSender.noteSessionStarted()

        // Resolve cliKey strings to enums on the binder thread (cheap, validates input early).
        val sourceEnum = runCatching { ScrcpyAudioSource.fromKey(source) }.getOrNull()
        val codecEnum = runCatching { ScrcpyAudioCodec.fromKey(codec) }.getOrNull()
        if (sourceEnum == null || codecEnum == null) {
            AppLogger.e(TAG, "startRecording: bad keys source=$source codec=$codec")
            recordingActive.set(false)
            journal.close()
            return null
        }

        AppLogger.i(TAG, "startRecording source=$source codec=$codec bitRate=$bitRate stereo=$stereo")
        // This capture's id, said at once (round 2, B1-2): the app reads it right after this call returns, and a finish line with
        // any other id is never this call's. Nothing the previous call left is answered from here.
        val finishId = finishIds.incrementAndGet()
        captureHealth.startAccepted(finishId)
        // Nothing the previous call left may be read as this call's turns (review C60).
        speakerTurnsHold.beginCall()

        // Heavy work (AudioRecord/encoder init or scrcpy launch) OFF the binder thread.
        postJob {
            val active = runCatching { startWithFallback(sourceEnum, codecEnum, bitRate, outFd, stereo, finishId, journal) }
                .onFailure { AppLogger.e(TAG, "startRecording failed (all paths): ${it.message}", it) }
                .getOrNull()
            if (active != null) {
                session = active
                onResult?.let { cb -> runCatching { cb(true, "started") } }
            } else {
                // Both paths failed and neither owns the fd now — close it so it isn't leaked, and
                // release the recording latch so a later attempt can run.
                runCatching { outFd.close() }
                journal.close()
                session = null
                // Its final line (round 3, B2-2): FAILED, nothing written; the app takes the empty-capture path at once.
                captureHealth.captureFailed(finishId, failedStartRoute)
                recordingActive.set(false)
                onResult?.let { cb -> runCatching { cb(false, failedStartRoute.ifEmpty { "all_paths" }) } }
            }
        }
        return finishId
    }

    override fun stopRecording() { if (!watchSafe(false) { callWatch.refusesLegacyStop() }) stopForWatch() } // design 2026-12-10 §5.5: never a live watch session
    override fun stopForWatch() {
        interruptIfOverdue()
        // Only the CAS winner tears down; idempotent against repeat/late calls.
        if (!recordingActive.compareAndSet(true, false)) {
            AppLogger.d(TAG, "stopRecording ignored: not recording")
            return
        }
        watchClaimed = false
        AppStartBinderSender.noteOwnerCall() // a stop that really tears a session down ends the app's ownership
        AppLogger.i(TAG, "stopRecording requested")
        // BLOCK this (synchronous) binder call until teardown finishes, so when the app's
        // release() returns the .ogg trailer is written and the file is complete. Otherwise the
        // app could move/read a truncated recording (the daemon's MediaMuxer.close happens in
        // session.stop). session.stop has its own internal grace/joins (~up to 4s).
        val done = CountDownLatch(1)
        val stopGeneration = stopDeadline.began(android.os.SystemClock.elapsedRealtime())
        // The interrupt is scheduled, not left to the next binder call (round 2, B1-4), on the recorder's main looper (idle in both
        // hosts; no new thread). It carries this stop's generation and does nothing to a later stop or the next start's job.
        runCatching {
            android.os.Looper.getMainLooper()?.let { looper ->
                android.os.Handler(looper).postDelayed({
                    stopDeadline.fireIfStill(stopGeneration, android.os.SystemClock.elapsedRealtime()) {
                        AppLogger.w(TAG, "stopRecording teardown exceeded ${com.baba.callvault.server.encoder.StopBudget.STOP_AWAIT_MS}ms; interrupting worker")
                        runCatching { worker.interrupt() }
                    }
                }, com.baba.callvault.server.encoder.StopBudget.STOP_AWAIT_MS)
            }
        }
        // From here the answer to captureDiagnostics() is this session's, read live: a reply before the teardown has ended
        // carries its finish line (UNFINALISED), never the previous call's levels.
        captureHealth.stopBegan(session)
        postJob {
            runCatching { session?.stop() }
                .onFailure { AppLogger.w(TAG, "stopRecording teardown error: ${it.message}") }
            // Collect the speaker turns before dropping the session — the app queries them after
            // this call returns, by which point there is nothing left to ask.
            speakerTurnsHold.store(
                runCatching { session?.speakerTurns().orEmpty() }.getOrElse {
                    AppLogger.w(TAG, "Could not read speaker turns: ${it.message}")
                    ""
                },
            )
            // A stop that finds no session (the app stopped while a VoIP start was still failing) keeps that reason.
            // An app-call session has no route line: only the carrier path chooses between direct and scrcpy.
            captureHealth.sessionEnded(session, if (session is VoipCaptureSession) "" else captureRoute)
            session = null
            stopDeadline.ended()
            done.countDown()
        }
        runCatching {
            // The reply waits as long as it always did (it blocks the app's release, on its main thread). A teardown still
            // running then is not cut: the session's encoder finishes the file on its own thread and the finish line says
            // when; a teardown still running past STOP_AWAIT_MS is interrupted by interruptIfOverdue (BabApps #432, #256).
            if (!done.await(com.baba.callvault.server.encoder.StopBudget.REPLY_WAIT_MS, TimeUnit.MILLISECONDS)) {
                AppLogger.w(TAG, "stopRecording: the teardown is still running after ${com.baba.callvault.server.encoder.StopBudget.REPLY_WAIT_MS}ms; answering now, the finish line says when the file is done")
            }
        }
    }

    /**
     * Taken by the start paths while they claim the recording latch, and by [releaseStrayCaptures] for its whole check and
     * release: a release then sees either a recording already claimed (and refuses) or runs before any start claims it.
     */
    private val captureGate = Any()

    /**
     * The takeover (G02-D2, BabApps #400, design W5-G02-D2 r3.1 §3.3): its atomic state, the trace the app reads back, the feed that
     * streams a new capture to the app, and the takeover itself. The proof is fail-closed until its own unit is wired.
     */
    private val takeoverState = TakeoverState()
    private val takeoverTrace = TakeoverTrace()

    /** What the #393 code reads from the phone's audio; real by default (see [RecorderAudioWorld]). A test fakes members of it. */
    internal val audioWorld = RecorderAudioWorld()
    /** The one live composite (a K1 takeover's or the direct capture's) and the port `switchCallSource` talks to (G02-D3). */
    private val compositeHolder = CompositeHolder()
    private val compositeTrace = CompositeTrace()
    private val takeoverFeed = TakeoverFeed(takeoverTrace, onEnded = { takeover.onFeedEnded() }, boottimeNanos = { audioWorld.boottimeNanos() }, holder = compositeHolder,
        outputOf = { pfd -> audioWorld.outputOf?.invoke(pfd) ?: android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd) })
    private val takeover: CaptureTakeover = CaptureTakeover(
        state = takeoverState,
        captureGate = captureGate,
        deps = AndroidTakeoverDeps(
            isRecordingNow = { recordingActive.get() },
            // An app-call capture that is ACTIVE: the latch is set (every VoIP start claims it) and the slot holds or builds a session. A finished
            // session stays in the slot on purpose (voipFarPartyHeard reads it after the stop) and must never refuse a takeover (G02-D2 r2, H2).
            hasVoipNow = { recordingActive.get() && voipSlot.holdsOrBuilds },
            proof = { sessions, stop -> audioWorld.proof?.invoke(sessions, stop) ?: ReleaseProofRunner.run(sessions, stop) },
            onRestored = { takeoverFeed.noteRestored() },
            world = audioWorld,
            compositeFactory = { spec, rate ->
                val live = LiveCaptureZeroRun.begin()
                newComposite(rate, spec.nearChannel, nearKnown = true, initialFar = FarSrc.SINK, publish = live::publishComposite, clearTrace = false)
            },
        ),
        feed = takeoverFeed,
        trace = takeoverTrace,
    )

    init {
        // Every record a handoff delivery opens is a session the release proof must see gone (design §3.3, M7).
        HandoffSource.onSessionOpened = takeoverState::noteSession
    }

    override fun isRecording(): Boolean {
        interruptIfOverdue()
        return recordingActive.get()
    }

    override fun destroy() {
        AppLogger.i(TAG, "destroy requested — stopping and exiting daemon")
        // A takeover's record goes first (M4): exitProcess would otherwise leave its op started, which only the heal ends.
        runCatching { takeover.stop() }.onFailure { AppLogger.w(TAG, "destroy: the takeover stop failed: ${it.javaClass.simpleName}") }
        stopRecording()
        // Give the worker a beat to finish the teardown post before we exit the process.
        workerHandler.post { exitProcess(0) }
    }

    // "Resilient recording" (Option B): create the privileged AudioRecord for the requested source,
    // extract the IAudioRecord + cblk, and DELIVER them to the app. Runs on the binder thread so the
    // synchronous push completes (app is capturing) before this returns true. Fast (create+extract).
    override fun startHandoff(source: String?, sampleRate: Int, channels: Int): Boolean {
        if (source == null || watchSafe(false) { callWatch.ownsCapture() }) { AppLogger.e(TAG, "startHandoff refused: ${if (source == null) "null source" else "a watch session holds the capture"}"); return false }
        AppLogger.i(TAG, "startHandoff source=$source rate=$sampleRate channels=$channels")
        speakerTurnsHold.beginCall() // a handoff call has no daemon turns; the last daemon call's are not its own (review C60)
        // Loaded lazily (not at daemon boot): a user who never enables Resilient recording should
        // not pay for the dlopen, and daemon boot is on the critical path of a call that is already
        // ringing. Idempotent, and cheap once loaded.
        if (!AudioHandoffNative.ensureLoadedFromApk(apkPath)) {
            AppLogger.e(TAG, "startHandoff: libaudiohandoff.so unavailable in the daemon")
            return false
        }
        return runCatching {
            synchronized(captureGate) {
                // Fix round 2 N3: a watch start that claimed (under this gate) after the check above refuses it; flags only, never the core's lock.
                if (watchClaimed && recordingActive.get()) { AppLogger.w(TAG, "startHandoff refused: a watch session holds the capture"); return@synchronized false }
                // A late re-arm (or a new call's delivery) must never open a second VOICE_CALL capture beside a running takeover's (Q39, design §3.3 M5).
                if (takeoverState.isBusy()) {
                    AppLogger.w(TAG, "startHandoff refused: a takeover is running")
                    return@synchronized false
                }
                // The first delivery of a call opens a new takeover generation; a re-arm only adds (design §3.3, M7, R5-M1).
                val first = takeover.onFirstDelivery()
                // This call's composite records only: a probe before K1 writes to them and K1's composite must not wipe those, so they are cleared here, once per call (a re-arm keeps them).
                if (first) compositeTrace.clear()
                val faults = DebugFaults.current()
                if (faults.has(DebugFaults.Fault.HANDOFF_END_FOR_GOOD) && !first) {
                    // Debug only (#400 device runs): the re-arm after the forced end is refused, so the capture ends for good.
                    AppLogger.w(TAG, "startHandoff: re-arm refused by the handoff_end_for_good fault")
                    return@synchronized false
                }
                val delivered = HandoffSource.deliverToApp(
                    RecorderBinderProvider.AUTHORITY, source, sampleRate, channels
                )
                if (delivered && first && faults.has(DebugFaults.Fault.HANDOFF_END_FOR_GOOD)) {
                    val after = faults.ms(DebugFaults.Fault.HANDOFF_END_FOR_GOOD).takeIf { it > 0 } ?: 5_000L
                    workerHandler.postDelayed({ runCatching { HandoffSource.releaseHeld() } }, after)
                }
                delivered
            }
        }.onFailure { AppLogger.w(TAG, "startHandoff error: ${it.message}") }.getOrDefault(false)
            .also { if (it) watchSafe(Unit) { callWatch.onAppSession() } } // review H2: a handoff capture is the app's call
    }

    // ---- VoIP capture (experimental) -------------------------------------------------------

    // Arms the loopback policy. Must happen BEFORE a VoIP call's audio track exists, so the app
    // calls this when the feature is switched on (and on daemon start), never at call time.
    override fun armVoipCapture(): Boolean {
        // A self-test in flight stops and leaves this arm in place; the note and the arm are one step against the test's check-then-arm.
        val ok = runCatching { CaptureSelfTestGate.armingStep { CaptureSelfTestGate.noteRealArm(); VoipAudioPolicy.arm() } }
            .onFailure { AppLogger.w(TAG, "armVoipCapture error: ${it.message}") }
            .getOrDefault(false)
        AppLogger.i(TAG, "armVoipCapture -> $ok")
        return ok
    }

    override fun voipCallAppUid(): Int =
        runCatching { VoipAppIdentity.currentVoiceCommUid() }
            .onFailure { AppLogger.d(TAG, "voipCallAppUid failed: ${it.message}") }
            .getOrDefault(VoipAppIdentity.UID_UNKNOWN)

    override fun voipCallAppUidSkipping(skipUids: IntArray?): Int =
        runCatching { VoipAppIdentity.currentVoiceCommUid(skipUids?.toSet().orEmpty()) }
            .onFailure { AppLogger.d(TAG, "voipCallAppUidSkipping failed: ${it.message}") }
            .getOrDefault(VoipAppIdentity.UID_UNKNOWN)

    override fun voipCallCandidates(excludedUids: IntArray?, readTelecom: Boolean): String =
        VoipCallCandidatesReads.answer(excludedUids?.toSet().orEmpty(), readTelecom, android.os.Process.myUid())

    override fun voipCallerName(packageName: String?): String? =
        runCatching { packageName?.let { VoipCallerName.resolve(it) } }
            .onFailure { AppLogger.d(TAG, "voipCallerName failed: ${it.message}") }
            .getOrNull()

    /** Only the self-test's idle checks read the audio mode through this; built on first use. */
    private val selfTestAudio by lazy { SystemAudioReader() }

    override fun captureSelfTest(): String {
        // W3-G15 §4.2: a second voice capture during a call silently drops the user's own side, so this runs only when the recorder
        // itself knows it is idle (see CaptureSelfTestGate). Read under the capture gate, so a start cannot claim the latch between
        // the read and the arm; a start that comes later is never refused for the test (the test gives way, see CaptureSelfTest).
        // The audio mode is read BEFORE the gate (a binder call that may stall around a call-mode change must never hold a start
        // behind a diagnostic); the reader is built there too. The stillIdle re-checks in CaptureSelfTest cover the gap.
        val audio = selfTestAudio
        val mode = audio.mode()
        val refusal = synchronized(captureGate) {
            CaptureSelfTestGate.refusal(recordingActive.get(), VoipAudioPolicy.isArmed, mode)
                ?: if (CaptureSelfTestGate.tryEnter()) null else CaptureSelfTestGate.Refusal.BUSY
        }
        if (refusal != null) {
            AppLogger.i(TAG, "captureSelfTest refused: ${refusal.word}")
            return "refused: ${refusal.word}"
        }
        // Off the caller's identity, as production capture is: VoipCaptureSession builds its records on
        // the worker thread, where the calling uid is our own. On a binder thread it is the app's, and
        // the null-Context AudioPolicy checks the sink against that.
        return try {
            runCatching {
                val token = android.os.Binder.clearCallingIdentity()
                try { CaptureSelfTest.run(stillIdle = { !recordingActive.get() && !CaptureSelfTestGate.realArmSeen() && audio.mode() == 0 }, captureRunning = { recordingActive.get() }) }
                finally { android.os.Binder.restoreCallingIdentity(token) }
            }.getOrElse { "error=${it.javaClass.simpleName}: ${it.message}" }
                .also { AppLogger.i(TAG, "captureSelfTest: $it") }
        } finally {
            CaptureSelfTestGate.leave()
        }
    }

    override fun voipCallAnswered(packageName: String?): Int =
        (packageName?.let { VoipCallerName.answerState(it) } ?: VoipCallerName.AnswerState.NO_NOTIFICATION).binderCode()

    override fun voipCallFacts(packageName: String?): String =
        packageName?.let { VoipCallerName.callFacts(it) }?.encode().orEmpty()

    override fun notificationListenerAccess(component: String?, allow: Boolean, userId: Int): String {
        // W3-G13 §3.2: only our own listener may be switched (the one component the app ever asks for).
        if (component == null) return "refused: no component"
        if (component != OUR_LISTENER) return "refused: not CallVault's listener"
        return PrivilegedGrants.setNotificationListener(component, allow, userId)
    }

    override fun voipFarPartyHeard(): Boolean = lastVoipSession?.farPartyHeard ?: false

    /**
     * Speaker turns from the recording that just stopped; "" when the capture could not produce
     * any (a mono route, or the scrcpy fallback). Read after [stopRecording], which is why the
     * value is kept rather than asked of a session that no longer exists.
     */
    override fun speakerTurns(): String = speakerTurnsHold.value

    override fun captureDiagnostics(): String {
        interruptIfOverdue()
        return captureHealth.value
    }

    override fun disarmVoipCapture() {
        AppLogger.i(TAG, "disarmVoipCapture requested")
        runCatching { VoipAudioPolicy.disarm() }
            .onFailure { AppLogger.w(TAG, "disarmVoipCapture error: ${it.message}") }
    }

    override fun startVoipRecording(codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?): Boolean =
        startVoipRecordingWith(codec, bitRate, outFd, null)

    private fun startVoipRecordingWith(codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?): Boolean {
        VoipCallerName.resetFallbackBudget()
        val journal = journalSink(journalFd)
        val stereo = consumeEncodeStereo() // first, for the same reason as startRecording
        // A new attempt: an earlier refusal's reason is gone before anything can refuse this one (Kotlin M1, A2-2).
        val attempt = startRefusals.begin()
        if (outFd == null || codec == null) {
            AppLogger.e(TAG, "startVoipRecording: null arg (codec=$codec fd=${outFd != null})")
            journal.close()
            return false
        }
        if (!VoipAudioPolicy.isArmed) {
            // Arming now would not help this call: routing was fixed when its track was created.
            AppLogger.e(TAG, "startVoipRecording refused: policy was not armed before the call")
            runCatching { outFd.close() }; journal.close()
            return false
        }
        // G03 §5.1 (#249, M8): a start whose every live call-voice track predates the arm would capture the near side only.
        // Refused, with the reason in the diagnostics slot. The live read is bounded: TIMEOUT MEANING unread, which starts.
        val livePlayers = (com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.LATE_START_PLAYERS, LATE_START_READ_MS) {
            VcPlayerIds.read(activeOnly = true)
        } as? com.baba.callvault.integrations.adb.BoundedResult.Done)?.value
        if (LateStartCheck.verdict(VoipAudioPolicy.armSnapshot, livePlayers) == LateStartCheck.Verdict.TOO_LATE) {
            AppLogger.w(TAG, "startVoipRecording refused: every call-voice track predates the capture policy (LateStartCheck)")
            // Its own field, never the diagnostics slot: a live or finishing capture's line is never touched.
            startRefusals.refuse(attempt, StartRefusals.TOO_LATE)
            runCatching { outFd.close() }
            return false
        }
        if (!RecordingLatch.claim(captureGate, recordingActive, takeoverState)) {
            AppLogger.w(TAG, "startVoipRecording ignored: already recording")
            runCatching { outFd.close() }; journal.close()
            return false
        }
        CaptureSelfTestGate.noteRealArm() // this call owns the policy now: a self-test in flight must not disarm it
        AppStartBinderSender.noteOwnerCall()
        // A new session starts the app-restart budget over, as the carrier path does (the handoff paths hold no daemon session).
        AppStartBinderSender.noteAppCallSessionStarted(::isRecording)
        val codecEnum = runCatching { ScrcpyAudioCodec.fromKey(codec) }.getOrNull()
        if (codecEnum == null) {
            AppLogger.e(TAG, "startVoipRecording: bad codec key $codec")
            recordingActive.set(false)
            runCatching { outFd.close() }; journal.close()
            return false
        }
        AppLogger.i(TAG, "startVoipRecording codec=$codec bitRate=$bitRate stereo=$stereo")
        speakerTurnsHold.beginCall() // review C60
        // So voipFarPartyHeard can never answer for a previous call if this one fails to open, and so a pause the
        // app sends before the worker has built the session is queued for it (C49).
        voipSlot.beginStart()
        // Nothing an earlier call left may be read as this call's (review N21), and this capture's id is said at once (round 2).
        val voipFinishId = finishIds.incrementAndGet()
        captureHealth.startAccepted(voipFinishId)
        // Heavy setup off the binder thread, matching startRecording.
        postJob {
            val started = runCatching {
                // Published with any queued pause applied before it starts (review C49).
                voipSlot.publishThenStart(VoipCaptureSession(codecEnum, bitRate, outFd, keepStereo = stereo, journal = journal, finishId = voipFinishId)) { it.start() }
            }.onFailure { AppLogger.e(TAG, "startVoipRecording failed: ${it.message}", it) }
            val active = started.getOrNull()
            if (active != null) {
                session = active
            } else {
                // The app was already told "started"; this is how it learns otherwise when the call ends (review N21).
                // A stop arriving meanwhile finds no session and leaves it (CaptureDiagnosticsSlot.sessionEnded).
                captureHealth.startFailed(
                    started.exceptionOrNull() ?: IllegalStateException("the capture session returned nothing")
                )
                // Also when the session could not even be built: no pause stays queued for it.
                voipSlot.withdraw()
                runCatching { outFd.close() }; journal.close()
                session = null
                recordingActive.set(false)
            }
        }
        return true
    }

    // Unsupported since 2.5.2 (W3-G15 §4.1): Track A's held track is declined research. The AIDL slot stays (RecorderTransactionCodesTest),
    // and the call touches nothing: not the speaker-turns hold, not the native library, no capture.
    override fun startHandoffHeld(source: String?, sampleRate: Int, channels: Int): Boolean {
        AppLogger.d(TAG, "startHandoffHeld: unsupported")
        return false
    }

    // ---- Privileged grants (shell-level, no root) -------------------------------------------

    override fun grantAppOp(packageName: String?, opName: String?, userId: Int): Boolean {
        if (packageName.isNullOrBlank() || opName.isNullOrBlank()) {
            AppLogger.e(TAG, "grantAppOp: null arg (package=$packageName op=$opName)")
            return false
        }
        // W3-G13 §3.2: the app grants only itself; no AIDL caller can ask the recorder to grant another package.
        if (packageName != com.baba.callvault.BuildConfig.APPLICATION_ID) {
            AppLogger.w(TAG, "grantAppOp: refused (not CallVault's package)")
            return false
        }
        return PrivilegedGrants.grantAppOp(packageName, opName, userId)
    }

    override fun grantRole(roleName: String?, packageName: String?, userId: Int): Boolean {
        if (roleName.isNullOrBlank() || packageName.isNullOrBlank()) {
            AppLogger.e(TAG, "grantRole: null arg (role=$roleName package=$packageName)")
            return false
        }
        if (packageName != com.baba.callvault.BuildConfig.APPLICATION_ID) {
            AppLogger.w(TAG, "grantRole: refused (not CallVault's package)")
            return false
        }
        return PrivilegedGrants.grantRole(roleName, packageName, userId)
    }

    override fun approveWirelessDebuggingNetwork(alwaysAllow: Boolean): String =
        approvalCalls.approveNetwork { WirelessDebuggingApproval.approveCurrentNetwork(alwaysAllow) }

    override fun setDebuggingSetting(key: String?, value: String?): String {
        // Flagged BEFORE the write: the change it causes can be heard before the write returns.
        if (key == "adb_wifi_enabled") value?.toIntOrNull()?.let { RecorderWdWatchHost.noteOwnWrite(it) }
        return DebuggingSettingWrite.run(key, value, busyReason = ::busyReason, put = WirelessDebuggingApproval::putGlobalSetting, current = WirelessDebuggingApproval::getGlobalSetting)
    }

    override fun liveZeroRunMs(): Long = LiveCaptureZeroRun.read()

    override fun liveAnyChannelZeroRunMs(): Long = LiveCaptureZeroRun.readAny()

    /** Level 4: six values `[all, any, near, farSelected, farVoiceCall, farSink]`; the first two are what an old app reads. The last four are a composite's own (none when no composite runs). */
    override fun liveZeroRunsMs(): LongArray = longArrayOf(LiveCaptureZeroRun.read(), LiveCaptureZeroRun.readAny()) + LiveCaptureZeroRun.readCompositeRuns()

    override fun wdEvidence(atEpochMs: Long): String = WdEvidenceProbe.collect(atEpochMs, com.baba.callvault.BuildConfig.APPLICATION_ID)

    override fun wdWatchSince(bootId: Int, seq: Long): Array<String>? = RecorderWdWatchHost.since(bootId, seq)

    override fun wifiTrust(op: String?, args: Array<String>?): String = wifiTrustOps.handle(op, args, ::busyReason) // BabApps #554

    /** Review H2: the latch, or a handoff record held for the app (a VOICE_CALL capture that never sets the latch). */
    internal fun watchBusy(): Boolean = isRecording() || HandoffSource.isHolding()
    override fun watchBusyNow(): Boolean = watchBusy()

    /**
     * The watch's start and startRecording3's (§5.4 step 7). Under the capture gate so a handoff delivery (also under it) and this start
     * see each other: a held handoff record refuses the watch (review H2), never a second VOICE_CALL capture beside it.
     */
    override fun startForWatch(source: String?, codec: String?, bitRate: Int, outFd: ParcelFileDescriptor?, journalFd: ParcelFileDescriptor?, onResult: com.baba.callvault.server.callwatch.StartResult?): Long? =
        synchronized(captureGate) {
            if (onResult != null && HandoffSource.isHolding()) {
                AppLogger.w(TAG, "call watch start refused: a handoff record is held")
                runCatching { outFd?.close() }; runCatching { journalFd?.close() }
                null
            } else startRecordingWith(source, codec, bitRate, outFd, journalFd, onResult).also { if (it != null) watchClaimed = onResult != null }
        }

    override fun allowBatteryUse(): String =
        BatteryAllowListWrite.run(
            com.baba.callvault.BuildConfig.APPLICATION_ID,
            busyReason = ::busyReason,
            exec = WirelessDebuggingApproval::addToBatteryAllowList,
        )

    override fun approveWifiNetworkKeepingSwitch(knownKeys: Array<String>?, salt: String?): String =
        approvalCalls.approveKeepingSwitch {
            WirelessDebuggingApproval.approveKeepingSwitch(knownKeys.orEmpty().toSet(), salt.orEmpty())
        }

    // Review N15: the recorder watches Wi-Fi joins itself (Shizuku mode); the app arms it on every connection.
    override fun armWifiJoinWatch(on: Boolean, knownKeys: Array<String>?, salt: String?): Boolean =
        wifiJoin.arm(on, knownKeys.orEmpty().toSet(), salt.orEmpty())

    override fun drainWifiJoinEvents(): Array<String> = wifiJoin.drain()

    override fun setEncodeStereo(stereo: Boolean) {
        encodeStereoNext.set(stereo)
    }

    /** Takes the stereo request for the start that is about to run, leaving mono for any later one. */
    private fun consumeEncodeStereo(): Boolean = encodeStereoNext.getAndSet(false)

    override fun hostUid(): Int = android.os.Process.myUid()

    override fun hostApkPath(): String = apkPath

    override fun setDiagnosticsEnabled(enabled: Boolean) {
        AppLogger.setRingEnabled(enabled)
        // Logged after enabling so the very first line in the ring says when collection began — which is
        // the difference between "the daemon logged nothing" and "the daemon was not collecting".
        AppLogger.i(TAG, "Diagnostics ring ${if (enabled) "enabled" else "disabled"} in the recorder host")
        // Re-state who this process IS, every time collection starts.
        //
        // It is logged at daemon startup too, but the ring is switched on later — so in practice the
        // identity line was always older than the collection and never appeared in a report at all
        // (zero occurrences in the first real export). It matters more than it looks: this process runs
        // as uid 2000, which belongs to com.android.shell, so Android's microphone indicator attributes
        // ANY capture here to "Shell". A user reporting "the Shell process has the microphone on" is
        // describing this process, and the report should say which pid that was.
        if (enabled) AppLogger.i(TAG, "recorder host identity: ${AudioAttribution.describe()}")
    }

    /**
     * Pauses or resumes the VoIP encode.
     *
     * Routed to [lastVoipSession] rather than to the generic `session`, because only a VoIP session
     * has a pause: the carrier path pauses in the app's own encoder and never reaches the daemon.
     * A no-op when nothing is recording, which is what a stale notification action looks like.
     */
    override fun setVoipPaused(paused: Boolean) {
        when (voipSlot.setPaused(paused)) {
            VoipSessionSlot.PauseResult.APPLIED -> Unit
            VoipSessionSlot.PauseResult.QUEUED -> AppLogger.i(TAG, "setVoipPaused($paused) queued: the VoIP session is still starting")
            VoipSessionSlot.PauseResult.IGNORED -> AppLogger.w(TAG, "setVoipPaused($paused) ignored: no VoIP session")
        }
    }

    /** Holds the app-call recording open across a carrier call. See the AIDL for why it is not a pause. */
    override fun setVoipSuspended(suspended: Boolean) {
        val active = lastVoipSession
        if (active == null) {
            AppLogger.w(TAG, "setVoipSuspended($suspended) ignored: no VoIP session")
            return
        }
        active.setSuspended(suspended)
    }

    override fun drainDiagnostics(): Array<String> = AppLogger.drainRing().toTypedArray()

    /**
     * Runs one named diagnostic dump as the shell user.
     *
     * The whitelist lives in [DiagnosticDumps], on this side of the binder, so the app can only ask
     * for a dump by name and never say what should run. See that class for why the app stopped
     * collecting these over its own ADB shell.
     */
    override fun diagnosticDump(key: String?, arg: String?): String? {
        if (key == null) return null
        watchSafe(null) { callWatch.dump(key) }?.let { return it } // call_watch / call_watch_log (design 2026-12-10 §5.8)
        if (key == RecorderBusy.DUMP_KEY) return busyReason().orEmpty()
        if (key == HANDOVER_CHILD_DUMP_KEY) return handoverChildFact()
        if (key == HandoverStay.DUMP_KEY) return if (HandoverStay.stayed) "1" else "0"
        // The takeover's own lines first, then the composite's (its records have another shape, so the app's takeover parser skips them and the composite parser reads them).
        if (key == TakeoverTrace.DUMP_KEY) return listOf(takeoverTrace.dump(), compositeTrace.dump()).filter { it.isNotEmpty() }.joinToString("\n")
        if (key == CompositeTrace.DUMP_KEY) return compositeTrace.dump()
        if (key == StartRefusals.ATTEMPT_KEY) return startRefusals.current().toString()
        if (key == StartRefusals.REFUSAL_KEY) return startRefusals.answer()
        if (key == HeldCapturesFact.DUMP_KEY) {
            return HeldCapturesFact(StrayCaptureRegistry.shared.liveSessionIds().size, HandoffSource.isHolding(), CaptureAudit.liveCount()).encode()
        }
        if (key == DebugLeakDump.KEY || key == DebugLeakDump.KEY_STOPPED) {
            return DebugLeakDump.handle(key, com.baba.callvault.BuildConfig.DEBUG) { stopOp -> leakCaptureForTest(stopOp) }
        }
        if (key == StaleRecorderScan.DUMP_KEY) return staleScan.last
        // G06-D (#277): what an earlier start of this uid's recorder wrote when it died while starting (see RecorderStartupLog).
        if (key == RecorderStartupLog.DUMP_KEY) return RecorderStartupLog.dump(java.io.File(RecorderStartupLog.pathFor(android.os.Process.myUid())))
        if (key == SecurityLast.DUMP_KEY) return SecurityLast.encode(clientPolicy)
        if (key == SecurityLast.HOST_PID_KEY) return android.os.Process.myPid().toString()
        if (key == SELF_STOP_DUMP_KEY) return AppStartBinderSender.selfStopFact()
        if (key == CALL_EPISODES_DUMP_KEY) return AppStartBinderSender.callEpisodesFact()
        if (key == CALL_EPISODES_DETAIL_DUMP_KEY) return AppStartBinderSender.callEpisodeDetailFact()
        // G07-E (#368): the two debugging-switch reads are answered in process (bounded, spawn fallback capped), not by a `settings` spawn.
        if (RecorderSettingRead.owns(key)) return settingRead.answer(key)
        return if (key == OtherRecordersLive.DUMP_KEY) OtherRecordersLive.read(::systemPackagesForUid) { DiagnosticDumps.run(key, arg) } else DiagnosticDumps.run(key, arg)
    }

    private val settingRead by lazy { RecorderSettingRead.create() }

    /** Debug builds only ([DebugLeakDump]): a started microphone capture that is never released, as the stuck-mic fault leaves one. */
    private fun leakCaptureForTest(stopOp: Boolean): String {
        val rate = 16_000
        val minBuf = android.media.AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        val record = HostAudioRecord.open(
            "debug leak", android.media.MediaRecorder.AudioSource.MIC, rate,
            android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, minBuf * 2,
        ) ?: error("could not open a record")
        HostAudioRecord.start("debug leak", record)
        // The stopped variant is the BabApps #414 shape: the op ends, the record stays registered and is never released.
        if (stopOp) record.stop()
        return "leaked session=${record.audioSessionId} recordingState=${record.recordingState} stopped=$stopOp pid=${android.os.Process.myPid()}"
    }

    /** Why this recorder must not be ended or have its captures released now, or null ([RecorderBusy]). */
    fun busyReason(): String? = RecorderBusy.reason(isRecording(), takeoverState.isBusy())

    /** False in the Shizuku-hosted recorder: Shizuku starts and replaces that one, never this process. */
    protected open val canRespawn: Boolean get() = true

    /** The provider authority this recorder delivers to, handed on to a successor. Set by [RecorderServer]. */
    @Volatile
    var deliveryAuthority: String = RecorderBinderProvider.AUTHORITY

    override fun respawnSuccessor(expectedApk: String?, nonce: String?): String {
        val why = SuccessorSpawn.refusal(canRespawn, busyReason(), apkPath, expectedApk, nonce)
        if (why != null) {
            AppLogger.i(TAG, "respawnSuccessor refused: $why")
            return "refused: $why"
        }
        // killStaleRecorders does not match a scrcpy child, so a stray one is ended here, before the old process goes.
        val strays = runCatching { ScrcpyChildren.killAll() }.getOrDefault(0)
        if (strays > 0) AppLogger.w(TAG, "respawnSuccessor: killed $strays stray scrcpy child(ren)")
        return runCatching {
            ChildEnv.forSuccessor(ProcessBuilder(SuccessorSpawn.command(apkPath, deliveryAuthority, nonce!!)), DaemonTrust.current).redirectErrorStream(true).start()
            AppLogger.i(TAG, "respawnSuccessor: started a successor from pid=${android.os.Process.myPid()}")
            "started from pid=${android.os.Process.myPid()}"
        }.getOrElse {
            AppLogger.w(TAG, "respawnSuccessor: could not start: ${it.message}")
            "refused: could not start the successor: ${it.javaClass.simpleName}: ${it.message}"
        }
    }

    /** What the last hand-over child did, for [HANDOVER_CHILD_DUMP_KEY]: empty until one was started. */
    @Volatile private var handoverChild: Process? = null

    override fun handoverToInstalled(installedApk: String?, nonce: String?): String {
        val readable = installedApk != null && runCatching { java.nio.file.Files.isReadable(java.nio.file.Paths.get(installedApk)) }.getOrDefault(false)
        val code = HandoverRefusal.check(
            canRespawn, busyReason(), nonce, installedApk, apkPath, readable,
            OwnProcessNames(com.baba.callvault.BuildConfig.APPLICATION_ID)::isOwnApkPath,
            SystemPackageReads.providerSourceDir(deliveryAuthority),
        )
        if (code != null) {
            AppLogger.i(TAG, "handoverToInstalled refused: ${code.name}")
            return HandoverRefusal.answer(code)
        }
        // Still needed (G13-D1's clear() no longer ends scrcpy): a stray child is ended here, before the old process goes.
        val strays = runCatching { ScrcpyChildren.killAll() }.getOrDefault(0)
        if (strays > 0) AppLogger.w(TAG, "handoverToInstalled: killed $strays stray scrcpy child(ren)")
        return runCatching {
            val cmd = SuccessorSpawn.handoverCommand(installedApk!!, deliveryAuthority, nonce!!, android.os.Process.myPid())
            handoverChild = ChildEnv.forSuccessor(ProcessBuilder(cmd), DaemonTrust.current).redirectErrorStream(true).start()
            AppLogger.i(TAG, "handoverToInstalled: started a successor from pid=${android.os.Process.myPid()}")
            HandoverRefusal.ANSWER_STARTED
        }.getOrElse {
            AppLogger.w(TAG, "handoverToInstalled: could not start: ${it.javaClass.simpleName}")
            HandoverRefusal.answer(HandoverRefusal.Code.COULD_NOT_START)
        }
    }

    /** `handover_child`: how the hand-over's child process ended (`none`, `running` or `exit:<n>`), one closed word for the app's `HO_CHILD` line. */
    private fun handoverChildFact(): String {
        val p = handoverChild ?: return "none"
        return runCatching { "exit:${p.exitValue()}" }.getOrDefault("running")
    }

    override fun releaseStrayCaptures(): String {
        // A takeover holds its lock for its whole open-and-install. The stray release waits for it only briefly and then REFUSES, doing
        // nothing (design §3.3 step 2); the busy flag below already refuses while one is running, this covers the gap before it is set.
        // An interrupted binder thread must answer, not throw out of onTransact (r2 Kotlin LOW): it refuses like a takeover that holds the lock.
        val gotLock = try {
            takeover.lock.tryLock(TakeoverTiming.STRAY_LOCK_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!gotLock) {
            takeoverTrace.note(TakeoverTrace.Event.STRAY_BUSY_TAKEOVER)
            AppLogger.i(TAG, "releaseStrayCaptures refused: a takeover holds the lock")
            return StrayReleaseReport(android.os.Process.myUid(), android.os.Process.myPid(), RecorderBusy.RECORDING_TEXT, emptySet(), emptyList(), 0, null, null).encode()
        }
        try {
            return releaseStrayCapturesLocked()
        } finally {
            takeover.lock.unlock()
        }
    }

    private fun releaseStrayCapturesLocked(): String {
        val reader = SystemAudioReader()
        val report = StrayRelease.run(
            hostUid = android.os.Process.myUid(),
            hostPid = android.os.Process.myPid(),
            busyReason = ::busyReason,
            registry = StrayCaptureRegistry.shared,
            killScrcpyChildren = ScrcpyChildren::killAll,
            readConfigs = reader::activeRecordings,
            releaseHandoff = { takeoverState.onStop(); HandoffSource.releaseHeldDescribed() },
            gate = { block -> synchronized(captureGate) { block() } },
            handoffGeneration = HandoffSource::generation,
        )
        AppLogger.i(TAG, "releaseStrayCaptures: ${report.describe()}")
        return report.encode()
    }

    override fun killStaleRecorders() {
        // Kills EVERY other CallVault recorder process, of either kind, leaving only this one.
        //
        // Both kinds have to go, and siblings as much as the other host:
        //  - the other host, because a mode switch must not leave the previous backend serving;
        //  - siblings of our own kind, because Shizuku starts a FRESH user service rather than reusing
        //    the old one after the app process is replaced, and a daemon(true) service outlives the app.
        //    Removing one through Shizuku only works while its args still match, so a service from an
        //    older app version cannot be reached that way at all.
        //
        // Measured on the OP9 across this work: an ADB daemon running in Shizuku mode, two sibling
        // user services, and a stale pair that survived an update, a switch and a restart.
        //
        // In process and bounded (G06-A, #214): no forked pgrep. What it did is answered by the stale_clear_last dump.
        staleScan.clear()
    }

    /** The in-process stale-recorder clear (G06-A); its last answer is the [StaleRecorderScan.DUMP_KEY] dump. */
    private val staleScan = StaleRecorderScan(
        myPid = android.os.Process.myPid(),
        kill = { pid -> android.system.Os.kill(pid, android.system.OsConstants.SIGKILL) },
        log = { AppLogger.i(TAG, it.render()) },
        warn = { AppLogger.w(TAG, it.render()) },
    )

    override fun takeOverCapture(
        pcmOut: ParcelFileDescriptor?,
        ctlOut: ParcelFileDescriptor?,
        source: String?,
        sampleRate: Int,
        channels: Int,
        callToken: Long,
    ): String = takeover.takeOver(pcmOut, ctlOut, source, sampleRate, channels, callToken).encode()

    /**
     * The #393 far-side switch (G02-D3, first+50, level 4). While the composite source and the probe reader are not built into this recorder their
     * ports are null: a probe answers UNAVAILABLE and a candidate open or switch answers REFUSED_NO_COMPOSITE, loudly, never a guess.
     * With the build's enable gate off (CallSwitchEnable) every call answers REFUSED_DISABLED.
     */
    private val callSourceSwitch = CallSourceSwitch(
        deps = object : SwitchDeps {
            override fun nowMs() = audioWorld.nowMs()
            // The call a token belongs to is open only while its handoff is. A direct-mode composite has no handoff: the first token it is asked with is bound to it.
            override fun callGeneration(callToken: Long): Long? =
                if (takeoverState.handoffOpen.get() && !takeoverState.isStaleToken(callToken)) takeoverState.handoffGen.get() else compositeHolder.directGeneration(callToken)
            // Only an app-call (VoIP) session is "another" capture: in direct mode the carrier recording itself is recordingActive, and it is the one that switches.
            override fun otherCaptureRunning() = recordingActive.get() && voipSlot.holdsOrBuilds
            override fun mixState(): MixState {
                audioWorld.mixState?.let { return it() }
                if (!VoipAudioPolicy.isArmed) return MixState.NOT_ARMED
                // Bounded: a timeout means unread, which is not TOO_LATE (LateStartCheck's own rule).
                val live = (com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.LATE_START_PLAYERS, LATE_START_READ_MS) {
                    VcPlayerIds.read(activeOnly = true)
                } as? com.baba.callvault.integrations.adb.BoundedResult.Done)?.value
                return if (LateStartCheck.verdict(VoipAudioPolicy.armSnapshot, live) == LateStartCheck.Verdict.TOO_LATE) MixState.TOO_LATE else MixState.READY
            }
            // No build is cleared for the K3 microphone yet: the owner's far-party check (V-11 / O-8) comes first.
            override fun micNearCleared() = false
        },
        enabled = { com.baba.callvault.services.recording.callswitch.CallSwitchEnable.isOn() },
        composite = compositeHolder,
        probePort = SinkProbe(openSink = { audioWorld.sinkOpen() }, readUids = { audioWorld.playerUids() }, nowMs = { audioWorld.nowMs() }, trace = compositeTrace),
    )

    /** The direct capture's composite: VOICE_CALL far until the app selects the sink; the user's channel is unknown until the app tells it with a switch call. */
    private val directCompositeFactory: (Int, LiveCaptureZeroRun.Session) -> CallComposite = { rate, live ->
        newComposite(rate, 0, nearKnown = false, initialFar = FarSrc.VC_FAR, publish = live::publishComposite)
    }

    /** One composite: the real sink host, the live runs published through [publish]. The user's channel is [nearChannel] once [nearKnown] (the app told it). */
    private fun newComposite(rate: Int, nearChannel: Int, nearKnown: Boolean, initialFar: FarSrc, publish: (LongArray) -> Unit, clearTrace: Boolean = true): CallComposite {
        if (clearTrace) compositeTrace.clear() // this call's records only (a K1 composite keeps the probe's, cleared at startHandoff)
        val host = audioWorld.sinkHost?.invoke(rate)
            ?: SinkReaderHost(rate, openSink = { audioWorld.sinkOpen() }, readUids = { audioWorld.playerUids() }, nowMs = { audioWorld.nowMs() })
        return CallComposite(
            rate, nearChannel, { audioWorld.nowMs() }, host, runs = CompositeRuns(rate, publish), initialFar = initialFar, nearKnown = nearKnown, trace = compositeTrace,
        )
    }

    /** #522: the app saw an accessibility change in an app call. Answers at once; the list work runs on the worker (see the AIDL). */
    override fun reassertA11yUid(reason: String?): String {
        if (!recordingActive.get()) return "v1;no-call"
        runCatching { lastVoipSession?.reassertA11y(A11yPayload.parse(reason).apps) }
        return "v1;queued"
    }

    override fun switchCallSource(target: String?, callToken: Long, seq: Int, flags: Int): String =
        runCatching { callSourceSwitch.switchCallSource(target, callToken, seq, flags) }
            .getOrElse { SwitchReply(SwitchCode.ERROR, FarSrc.VC_FAR, NearSrc.VC, seq) }
            .encode()

    override fun stopHandoff() {
        AppLogger.i(TAG, "stopHandoff requested")
        // Never waits (design §3.3): a CAS, the takeover record taken through the slot, then the held record's take-once release.
        runCatching { takeover.stop() }
            .onFailure { AppLogger.w(TAG, "stopHandoff error: ${it.message}") }
    }

    /**
     * Starts capture, preferring the FAST direct AudioRecord pipeline and falling back to scrcpy.
     *
     * The direct path ([DirectAudioRecorderSession]) spawns no child process and needs no scrcpy jar, so
     * it begins capturing near-instantly — used whenever it can handle the source+codec on this device
     * ([DirectAudioRecorderSession.supports]). If it throws during setup it releases its own resources
     * WITHOUT closing [outFd], so the live fd can still be handed to scrcpy. Throws if BOTH paths fail.
     */
    private fun startWithFallback(
        source: ScrcpyAudioSource,
        codec: ScrcpyAudioCodec,
        bitRate: Int,
        outFd: ParcelFileDescriptor,
        stereo: Boolean,
        finishId: Long,
        journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
    ): RecordingSession {
        captureRoute = CaptureRoute.scrcpyDirectUnsupported()
        failedStartRoute = ""
        if (DirectAudioRecorderSession.supports(source, codec)) {
            // The composite of a stereo VOICE_CALL capture exists only in a build with the feature on (the enable gate): off, this capture is exactly what it always was.
            val composed = com.baba.callvault.services.recording.callswitch.CallSwitchEnable.isOn()
            val direct = DirectAudioRecorderSession(
                source, codec, bitRate, outFd, keepStereo = stereo, finishId = finishId, journal = journal,
                compositeFactory = if (composed) directCompositeFactory else null,
                compositeHolder = if (composed) compositeHolder else null,
            )
            val directStart = runCatching { direct.start() }
                .onFailure { AppLogger.w(TAG, "Direct capture unavailable, falling back to scrcpy: ${it.message}") }
            if (directStart.isSuccess) {
                AppLogger.i(TAG, "Recording via DIRECT AudioRecord — source=${source.cliKey} codec=${codec.cliKey}")
                captureRoute = CaptureRoute.direct()
                return direct
            }
            // Said where the app's log can show it: the daemon's own ring only reaches a report if debug was on (review C131).
            captureRoute = CaptureRoute.scrcpyAfterDirectFailure(directStart.exceptionOrNull() ?: IllegalStateException("no reason"))
        }
        // Checked before the extractor opens it as a zip. A `daemon(true)` Shizuku service outlives the
        // app, and an app update moves the APK to a new hashed directory — so a surviving service holds
        // a path to a file that no longer exists. Left to ZipFile that surfaces as a NoSuchFileException
        // stack trace with nothing in it that names the actual problem.
        if (!java.io.File(apkPath).exists()) {
            throw java.io.IOException(
                "This recorder process is stale: its APK ($apkPath) no longer exists, so scrcpy cannot " +
                    "be extracted. The app was updated while the service kept running; the service must " +
                    "be restarted (Shizuku does that when the service version changes)."
            )
        }
        // scrcpy needs its extracted, hash-checked jar. A root host with no root-only folder is refused: nothing runs, and the route says why.
        val freshJar = try {
            ScrcpyJarExtractor.ensureScrcpyJar(apkPath)
        } catch (refused: ScrcpyJarRefused) {
            failedStartRoute = CaptureRoute.scrcpyRefused()
            throw refused
        }
        // scrcpy always writes stereo. When the user asked for stereo, give it the stereo floor so the
        // fallback is not the starved file #74 exists to avoid; otherwise leave it exactly as it was.
        val scrcpyRate = StereoBitRate.requestedRate(codec, bitRate, if (stereo) StereoBitRate.STEREO else StereoBitRate.MONO)
        // The scrcpy fallback gets the journal only if the direct attempt wrote nothing into it; otherwise its records would not match.
        val scrcpyJournal = if ((journal as? com.baba.callvault.media.journal.StreamJournalSink)?.started == true) { journal.close(); com.baba.callvault.media.journal.JournalSink.None } else journal
        val scrcpy = RecorderSession(source, codec, scrcpyRate, outFd, freshJar, finishId = finishId, journal = scrcpyJournal, clearStaleServers = { staleScan.clearScrcpy() })
        try {
            scrcpy.start()
        } catch (t: Throwable) {
            // A child that was launched before the start failed is still holding the audio source; end it now (review C131).
            AppLogger.w(TAG, "scrcpy start failed (${t.message}); ending its child before giving up")
            runCatching { scrcpy.stop() }
            throw t
        }
        AppLogger.i(TAG, "Recording via scrcpy — source=${source.cliKey} codec=${codec.cliKey}")
        return scrcpy
    }

    private val LATE_START_READ_MS = 300L

    companion object {
        /** The one notification listener the app asks this recorder to switch (W3-G13 §3.2). */
        private val OUR_LISTENER: String =
            com.baba.callvault.BuildConfig.APPLICATION_ID + "/" + com.baba.callvault.services.recording.VoipRingListenerService::class.java.name

        /**
         * What [recorderApiLevel] answers: 1 = startRecording2 / startVoipRecording2 exist (G02-E §2c); 2 = handoverToInstalled (G04-D2, first+48);
         * 3 = takeOverCapture (first+49); 4 = switchCallSource (first+50); 5 = the nine call-watch slots (first+53..first+61). Assigned together with the AIDL slot (AIDL-SLOTS.md, 2026-12-03).
         */
        const val RECORDER_API_LEVEL = 5

        private const val TAG = "CV:RecorderServer"


        /**
         * The transaction Shizuku's server sends to shut a user service down.
         *
         * Not ours to choose: it is fixed by Shizuku, and confirmed against `RikkaApps/Shizuku-API`'s
         * demo `IUserService.aidl` (`void destroy() = 16777114;`) on 2026-08-24.
         */
        /** The dump key of the daemon's last self-stop; answered here, not by [DiagnosticDumps]. */
        const val SELF_STOP_DUMP_KEY = "self_stop"
        const val HANDOVER_CHILD_DUMP_KEY = "handover_child"
        const val CALL_EPISODES_DUMP_KEY = "call_episodes"
        const val CALL_EPISODES_DETAIL_DUMP_KEY = "call_episodes_detail"
        const val SHIZUKU_DESTROY_TRANSACTION = 16777114

        /** [voipCallAnswered] answers; the binder carries an int, so the enum stops here. */
        const val VOIP_ANSWERED = 1
        const val VOIP_RINGING = 0
        const val VOIP_NO_TIMER = -1
        const val VOIP_NO_NOTIFICATION = -2
        const val VOIP_UNKNOWN = -3 // notice unreadable (no list command, dump failed): the hold releases on it
    }
}
