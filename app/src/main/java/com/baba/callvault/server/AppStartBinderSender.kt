/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.baba.callvault.utils.AppLogger
import java.lang.reflect.Proxy
import java.util.concurrent.Executors

/**
 * Runs inside the recorder daemon: sends the daemon's binder to the app again whenever the app's process starts
 * (BabApps item 115).
 *
 * Without it the binder is delivered once, when the daemon is launched. If the app is stopped (Active apps -> Stop)
 * the daemon survives, but the next call starts a new app process that has no binder, so it killed the live daemon
 * and launched another over ADB, which cannot happen away from Wi-Fi: the call was lost with a recorder running.
 *
 * That event fires only when the app's uid goes from idle to active. It does NOT fire when the main process is killed
 * and restarted while another process of the app (`:drive`) keeps the uid active: on the OnePlus 9 (2026-11-22) the app
 * was killed mid-call and restarted for a service, no event came, and the restarted app killed the recording daemon.
 * So the daemon also watches the app's provider binder (the provider lives in the main process) and, when it dies
 * while recording, delivers again after a short wait, with retries ([AppDeathRedelivery]). A delivery starts the app's
 * process itself. Idle daemons do not do this: they must not restart an app the user stopped.
 *
 * Mirrors Shizuku's `BinderSender` (RikkaApps/Shizuku, server/.../BinderSender.java): the server registers an
 * activity-manager uid observer and, when the client app's uid becomes active, calls its provider's `sendBinder`.
 * Shizuku subclasses the hidden `IUidObserver.Stub`; this runs from a bare `app_process` with no hidden-API stubs, so
 * the observer is a [Binder] answering the interface's one transaction we asked for (see [register]) and a [Proxy]
 * of the interface that hands the activity manager that binder. Everything is reflection, and any failure only means
 * the app falls back to launching over ADB, as it did before.
 */
internal object AppStartBinderSender {

    private const val TAG = "CV:RecorderServer"
    private const val OBSERVER_DESCRIPTOR = "android.app.IUidObserver"

    /** ActivityManager.UID_OBSERVER_ACTIVE: ask only for "a uid became active", so every call we get carries a uid first. */
    private const val UID_OBSERVER_ACTIVE_FALLBACK = 1 shl 3

    /** ActivityManager.PROCESS_STATE_UNKNOWN: no process-state cut point. */
    private const val NO_CUTPOINT = -1

    /** A hand-over starts the app's process itself, which fires the observer again; ignore that echo. */
    private const val ECHO_WINDOW_MS = 4_000L

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "cv-binder-sender").apply { isDaemon = true } }

    @Volatile
    private var lastSentAt = 0L

    @Volatile
    private var watchedProvider: IBinder? = null

    private val appDeathRecipient = IBinder.DeathRecipient { onAppDied() }

    @Volatile
    private var deathContext: DeathContext? = null

    private class DeathContext(
        val binder: IBinder, val authority: String, val apkPath: String,
        val isRecording: () -> Boolean, val stopRecording: () -> Unit,
        val wake: WakeStrategy = WakeStrategy.SEND_BINDER,
    )

    /**
     * How a host wakes the app after its death (W3-G05 §4.1): the standalone host hands over its own binder, which the app takes; the
     * Shizuku host only touches the provider, because the app binds that host through Shizuku itself.
     */
    internal enum class WakeStrategy { SEND_BINDER, TOUCH_PROVIDER }

    /** Test seam: forgets the registered death watch, so one test's registration never reaches another test's client calls. */
    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        deathContext = null
        watchedProvider = null
        ownerTouch = null
        idleReturnForTest = null
        synchronized(recentClientPids) { recentClientPids.clear() }
    }

    /** The Shizuku host's provider touch (null in the standalone host, which learns the provider binder from its own deliveries). */
    @Volatile
    private var ownerTouch: OwnerWatchTouch? = null

    /** Test seam: the Shizuku host's touch gate, with its reads replaced, so a client call's wiring to it can be driven without an activity manager. */
    @androidx.annotation.VisibleForTesting
    internal fun installOwnerTouchForTest(touch: OwnerWatchTouch) {
        ownerTouch = touch
    }

    /** The wake strategy of the registered death watch, or null when none is registered (tests and the dump). */
    internal fun watchStrategy(): WakeStrategy? = deathContext?.wake

    /** The watch's post-call wake (§5.5): one wake step with the registered death watch's strategy; false when none is registered. */
    /** The app's own uid, from the provider the binder was delivered through; null when no binder was ever delivered or the lookup failed. The witness's foreign probes need it. */
    internal fun appUidForWatch(): Int? = deathContext?.let { ctx -> runCatching { resolveAppUid(ctx.authority) }.getOrNull() }

    internal fun wakeAppForWatch(): Boolean = deathContext?.let { wakeApp(it.binder, it.authority, it.apkPath, it.wake) } ?: false

    /** One wake step: the standalone host's hand-over, or the Shizuku host's touch. True when the provider answered. */
    internal fun wakeApp(binder: IBinder, authority: String, apkPath: String, wake: WakeStrategy): Boolean =
        when (wake) {
            WakeStrategy.SEND_BINDER -> BinderDelivery.redeliverBinderToApp(binder, authority, apkPath)
            WakeStrategy.TOUCH_PROVIDER -> BinderDelivery.touchProvider(authority)
        }

    private fun startDeathWatch(
        binder: IBinder, authority: String, apkPath: String, isRecording: () -> Boolean, stopRecording: () -> Unit,
        wake: WakeStrategy = WakeStrategy.SEND_BINDER,
    ) {
        deathContext = DeathContext(binder, authority, apkPath, isRecording, stopRecording, wake)
        BinderDelivery.onProviderBinder = ::watchProvider
        BinderDelivery.lastProviderBinder?.let(::watchProvider)
    }

    /** Links to the death of the app's provider binder (once per binder); a delivery after a restart brings a new one. */
    private fun watchProvider(provider: IBinder) {
        synchronized(this) {
            if (watchedProvider === provider) return
            runCatching { watchedProvider?.unlinkToDeath(appDeathRecipient, 0) }
            try {
                provider.linkToDeath(appDeathRecipient, 0)
                watchedProvider = provider
                AppLogger.i(TAG, "Watching the app's provider binder: if the app dies while this daemon records, it is handed the binder again")
            } catch (t: Throwable) {
                watchedProvider = null
                AppLogger.w(TAG, "Could not watch the app's provider binder (${t.message}); the app is not handed the binder again after its death")
            }
        }
    }

    private val clientSignals = ClientSignals()

    /** Call episodes seen since the current recording began (N16c); read through [callEpisodesFact]. Reset by [noteSessionStarted]. */
    private val callEpisodes = CallEpisodes()

    /** The dump the app queries ("call_episodes"): "call_episodes=<n> unreadable=<0|1>". */
    fun callEpisodesFact(): String = callEpisodes.fact()

    private val episodeDetail = EpisodeDetail()

    /** The dump the app queries ("call_episodes_detail"): a bounded summary for the verdict line (no log file exists here with debug logging off). */
    fun callEpisodeDetailFact(): String = episodeDetail.format()

    /** Wall-clock time this daemon last finished a recording itself (self-stop), or 0. Read through [selfStopFact]. */
    @Volatile private var selfStopAtMillis = 0L

    /** The dump the app queries ("self_stop"): "self_stop_at=<ms>" or "none". */
    fun selfStopFact(): String = selfStopAtMillis.takeIf { it > 0L }?.let { "self_stop_at=$it" } ?: "none"

    /**
     * The process ids that recently called this host (the app's main process and its `:drive` copier). The exit record of the app's death
     * is matched by one of them (BabApps #533, [ExitInfoRead.pick]); a record of another process never is, whatever its id.
     */
    private val recentClientPids = java.util.ArrayDeque<Int>()

    private fun rememberClientPid(pid: Int) {
        if (pid <= 0 || pid == android.os.Process.myPid()) return
        synchronized(recentClientPids) {
            if (recentClientPids.contains(pid)) return
            if (recentClientPids.size >= MAX_CLIENT_PIDS) recentClientPids.removeFirst()
            recentClientPids.addLast(pid)
        }
    }

    private fun clientPids(): Set<Int> = synchronized(recentClientPids) { recentClientPids.toSet() }

    /** Called for every transaction an app process makes on this daemon's binder: the app holds the binder. */
    fun noteClientCall() {
        rememberClientPid(Binder.getCallingPid())
        // r4 M1: any binder call from the app's uid is a sign of the app, for the call watch's "no sign since the death".
        if (Binder.getCallingUid() >= android.os.Process.FIRST_APPLICATION_UID) com.baba.callvault.server.callwatch.CallWatchSignals.appSign()
        lastClientCallElapsed = android.os.SystemClock.elapsedRealtime()
        clientSignals.noteHold(lastClientCallElapsed)
        // The Shizuku host after an app death: the restarted app's provider is a new binder, and its first call on this host is the
        // moment to link to it again (bounded per death, off this binder thread; see OwnerWatchTouch).
        if (watchedProvider == null) ownerTouch?.request()
    }

    @Volatile private var lastClientCallElapsed = 0L

    /** Milliseconds since the app last called this recorder; null when it never has (in this process). */
    fun sinceLastClientCallMs(): Long? = lastClientCallElapsed.takeIf { it != 0L }?.let { android.os.SystemClock.elapsedRealtime() - it }

    /** Called by a start that won the recording latch or a stop that tore a session down (never by a refused call, nor by the handoff calls: they never touch the daemon's session): the app owns it. */
    fun noteOwnerCall() = clientSignals.noteOwner(android.os.SystemClock.elapsedRealtime())

    private val restartCycles = RestartCycles()

    /** A new recording session starts the restart budget over (the cap is per session, not per daemon lifetime). */
    fun noteSessionStarted() {
        restartCycles.onSessionStarted()
        callEpisodes.reset()
        episodeDetail.reset()
        episodeGen++ // ends a previous session's sampler; a carrier session counts no episodes (it reads 0)
    }

    /** An app-call session: as [noteSessionStarted], plus the episode sampler (only app calls need the count; carrier sessions skip its battery cost). */
    fun noteAppCallSessionStarted(isRecording: () -> Boolean) {
        noteSessionStarted()
        startEpisodeSampler(isRecording)
    }

    @Volatile
    private var loopGeneration = 0

    /** The extra call signals the orphan watch and the episode counter both read, so they cannot disagree about "a call is up". */
    private fun callSignals(audio: AudioProbe, telecom: TelecomProbe) = listOf(
        CallSignal("foreign voice-communication recorder", { audio.recordingProbeAbsent }, audio::foreignVoiceCommRecorderActive),
        CallSignal("Telecom in-call flag", { telecom.absent }, telecom::isInCall),
    )

    @Volatile
    private var episodeGen = 0

    /**
     * Counts call episodes for the whole recording session in BOTH hosts (the Shizuku host has no app-death watch, so the
     * count used to stay 0 there and N16c judged every app-call orphan cut off). The thread ends when the recording ends,
     * a newer session starts, or [isRecording] throws.
     */
    private fun startEpisodeSampler(isRecording: () -> Boolean) {
        val gen = ++episodeGen
        EpisodeSamplerLauncher.launch(callEpisodes, { AppLogger.w(TAG, it.render()) }, episodeDetail) {
            val thread = Thread({
                val audio = AudioProbe()
                val telecom = TelecomProbe()
                val extras = callSignals(audio, telecom)
                episodeDetail.unsupported(extras.filter { it.absent() }.map { it.name })
                extras.filter { it.absent() }.forEach { AppLogger.i(TAG, "Call signal '${it.name}' is not available on this ROM; the episode count does not use it") }
                var unreadable = emptyList<String>()
                var playbackUp = false
                val s = CallEpisodeSampler(
                    read = {
                        val mode = audio.mode()
                        val playback = audio.voiceCommPlaybackActive()
                        playbackUp = playback == true
                        val reading = CallSignals.read(extras)
                        unreadable = listOfNotNull("audio mode".takeIf { mode == null }, "voice-communication playback".takeIf { playback == null }) + reading.unreadable
                        CallEpisodeSampler.combine(mode?.let(OrphanSelfStop::isCallAudioMode), playback, reading.values)
                    },
                    unreadableNames = { unreadable },
                    isRecording = { runCatching(isRecording).getOrDefault(false) },
                    isCurrent = { gen == episodeGen },
                    episodes = callEpisodes,
                    now = android.os.SystemClock::elapsedRealtime,
                    log = { AppLogger.i(TAG, it.render()) },
                    detail = episodeDetail,
                    // The call-voice player (VOICE_COMMUNICATION) is what the ring dip policy treats as the answer.
                    answerSign = { playbackUp },
                )
                while (s.tick()) runCatching { Thread.sleep(EPISODE_TICK_MS) }
            }, "cv-call-episodes")
            thread.isDaemon = true
            thread.start()
        }
    }

    private fun onAppDied() {
        val ctx = deathContext ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        // §5.5 (r2 M8): a watch session's capture is the watch's own: it ends it on its carrier rule, never the orphan loop.
        val recording = runCatching { ctx.isRecording() }.getOrDefault(false) && !com.baba.callvault.server.callwatch.CallWatchSignals.watchOwnsCapture()
        val generation: Int
        val mayRestart: Boolean
        synchronized(this) {
            watchedProvider = null
            generation = ++loopGeneration
            mayRestart = recording && restartCycles.tryStart(now)
        }
        ownerTouch?.onAppDied()
        val diedAtWall = System.currentTimeMillis()
        com.baba.callvault.server.callwatch.CallWatchSignals.appDied(
            readStopped = { isAppStopped(ctx.authority) },
            readExit = { appPackage(ctx.authority)?.let { ExitInfoRead.read(it, clientPids(), diedAtWall) } ?: ExitInfoRead.Result.UNREADABLE },
        )
        if (!recording) {
            // The standalone host brings an idle app back with the call it already makes (G07-D). The Shizuku host does so only after the
            // phone closed it (BabApps #533, IdleDeathReturn.Env.oemOnly): an ordinary idle death is left to the next call's broadcast.
            startIdleReturn(ctx, generation, System.currentTimeMillis())
            return
        }
        if (mayRestart) {
            AppLogger.i(TAG, "The app's process died while recording; handing the binder over again (cycle ${restartCycles.count()} of ${AppDeathRedelivery.MAX_CYCLES})")
        } else {
            AppLogger.w(TAG, "The app's process died while recording; NOT restarting it again (cycles=${restartCycles.count()}): " +
                "an app killer or a crash loop would be fed. The recording continues unowned; this daemon will finish it when the call ends")
        }
        spawn("cv-orphan-watch") { watchLoop(ctx, generation, now, mayRestart) }
    }

    /**
     * One thread per idle death (G07-D, [IdleDeathReturn]): ends at the first rule that says so, and its waits end within a second of a
     * newer death, so a crash loop never piles threads up.
     */
    private fun startIdleReturn(ctx: DeathContext, generation: Int, diedAtWallMs: Long) {
        val env = object : IdleDeathReturn.LoggingEnv() {
            override fun oemOnly() = ctx.wake == WakeStrategy.TOUCH_PROVIDER
            override fun tellCapSpent(returns: Int): IdleDeathReturn.CapTold = OemCapNotice.post()
            override fun readExit(): ExitInfoRead.Result {
                val pkg = appPackage(ctx.authority)
                    ?: return ExitInfoRead.Result.UNREADABLE.copy(attempts = listOf(ExitInfoRead.Attempt(ExitInfoRead.Source.NONE, ExitInfoRead.Outcome.PACKAGE_UNRESOLVED)))
                return ExitInfoRead.read(pkg, clientPids(), diedAtWallMs, DebugFaults.current().text(DebugFaults.Fault.OEM_EXIT_TEXT))
            }
            override fun isCurrent() = generation == loopGeneration
            override fun isRecording() = ctx.isRecording()
            override fun mainProcessRunning(): Boolean? = appPackage(ctx.authority)?.let { IdleDeathReturn.ProcessList.mainRunning(it) }
            override fun isStopped() = isAppStopped(ctx.authority)
            // One exists() per app death, no polling (G04-D2 §2.11).
            override fun apkGone() = !java.nio.file.Files.exists(java.nio.file.Paths.get(ctx.apkPath))
            override fun deliver(): Boolean {
                // The echo window opens BEFORE the wake (the uid observer can fire as the process starts) and again after it (Kotlin M4).
                lastSentAt = android.os.SystemClock.elapsedRealtime()
                val ok = wakeApp(ctx.binder, ctx.authority, ctx.apkPath, ctx.wake)
                lastSentAt = android.os.SystemClock.elapsedRealtime()
                return ok
            }
            override fun sleep(ms: Long): Boolean {
                var left = ms
                while (left > 0) {
                    if (generation != loopGeneration) return false
                    val slice = minOf(left, IDLE_SLICE_MS)
                    try {
                        Thread.sleep(slice)
                    } catch (e: InterruptedException) {
                        return false
                    }
                    left -= slice
                }
                return generation == loopGeneration
            }
        }
        val seam = idleReturnForTest
        if (seam != null) {
            seam(env)
            return
        }
        spawn("cv-idle-return") { IdleDeathReturn.run(env) }
    }

    /** The one place this file starts a daemon thread for a death (the raw-thread allowance of this file counts it once). */
    private fun spawn(name: String, body: () -> Unit) {
        Thread(body, name).apply { isDaemon = true }.start()
    }

    /** Test seam: takes the idle death's [IdleDeathReturn.Env] instead of starting its thread, so a test sees WHETHER and WITH WHAT it would run. */
    @Volatile
    @androidx.annotation.VisibleForTesting
    internal var idleReturnForTest: ((IdleDeathReturn.Env) -> Unit)? = null

    /**
     * One thread per app death while recording; each tick is [OrphanWatch.step]. It finishes the recording itself once
     * the call is over and no app has attached (the trailer is written, the app's cut-off rescue publishes it later) and
     * offers the binder again on the [AppDeathRedelivery] schedule, never to a force-stopped app.
     */
    private fun watchLoop(ctx: DeathContext, generation: Int, diedAt: Long, mayRestart: Boolean) {
        val watch = OrphanWatch(mayRestart = mayRestart, diedAt = diedAt)
        val audio = AudioProbe()
        val telecom = TelecomProbe()
        val extras = callSignals(audio, telecom)
        extras.filter { it.absent() }.forEach { AppLogger.i(TAG, "Call signal '${it.name}' is not available on this ROM; the self-stop does not wait for it") }
        val unreadableLogged = mutableSetOf<String>()
        while (true) {
            val now = android.os.SystemClock.elapsedRealtime()
            val mode = audio.mode()
            val playback = audio.voiceCommPlaybackActive()
            val extra = CallSignals.read(extras)
            val step = watch.step(
                now = now,
                current = generation == loopGeneration,
                recording = runCatching { ctx.isRecording() }.getOrDefault(false),
                clientHolds = clientSignals.holdsSince(diedAt),
                clientOwns = clientSignals.ownsSince(diedAt),
                callUp = mode?.let(OrphanSelfStop::isCallAudioMode),
                voiceCommActive = playback,
                // A LINE call on hold or muted shows no call mode and no playback: a foreign VOICE_COMMUNICATION recorder or Telecom's
                // own in-call flag still says it is up.
                otherCallSignals = extra.values,
                packageStopped = { isAppStopped(ctx.authority) },
            )
            if (watch.consumeRedeliveryCancelled()) AppLogger.i(TAG, "The app holds the binder; no more re-deliveries (the self-stop still runs until it claims the session)")
            if (step.audioUnreadable) {
                val names = listOfNotNull("audio mode".takeIf { mode == null }, "voice-communication playback".takeIf { playback == null }) + extra.unreadable
                names.filter { unreadableLogged.add(it) }.forEach { AppLogger.w(TAG, "Cannot read the call signal '$it'; not stopping the unowned recording") }
            }
            if (step.appForceStopped) AppLogger.i(TAG, "app was force-stopped; not reopening it")
            if (step.stoppedUnknown) AppLogger.w(TAG, "Cannot tell whether the app was force-stopped; delivering at most once")
            when (step.action) {
                OrphanWatch.Action.SUPERSEDED -> return
                OrphanWatch.Action.APP_RETURNED -> {
                    AppLogger.i(TAG, "The app claimed the session again; watch over (after ${watch.attempts} delivery attempt(s))")
                    return
                }
                OrphanWatch.Action.RECORDING_ENDED -> {
                    AppLogger.i(TAG, "Not recording any more; watch over (after ${watch.attempts} delivery attempt(s))")
                    return
                }
                OrphanWatch.Action.SELF_STOP -> {
                    // The app may have come back during this very tick: never stop a recording it now owns.
                    if (clientSignals.ownsSince(diedAt)) {
                        AppLogger.i(TAG, "The app claimed the session just before the self-stop; leaving the recording to it")
                        return
                    }
                    AppLogger.i(TAG, "the call ended with no app attached; stopping and finalising the recording myself (audio mode $mode)")
                    runCatching { ctx.stopRecording() }.onFailure { AppLogger.e(TAG, "Self-stop failed: ${it.message}", it) }
                    val stillRecording = runCatching { ctx.isRecording() }.getOrDefault(true)
                    // The fact the app asks for over the dump binder call: only a recording this daemon finalised itself is
                    // saved in full later (a recording cut by SIGTERM never gets one).
                    if (!stillRecording) selfStopAtMillis = System.currentTimeMillis()
                    AppLogger.i(TAG, "Self-stop done; recording=$stillRecording")
                    return
                }
                OrphanWatch.Action.DELIVER -> {
                    val delivered = runCatching { wakeApp(ctx.binder, ctx.authority, ctx.apkPath, ctx.wake) }
                        .onFailure { AppLogger.w(TAG, "Re-delivery after the app's death threw: ${it.message}") }
                        .getOrDefault(false)
                    lastSentAt = android.os.SystemClock.elapsedRealtime()
                    watch.onDelivered(lastSentAt)
                    AppLogger.i(TAG, "Re-delivery after the app's death, attempt ${watch.attempts} of ${AppDeathRedelivery.MAX_ATTEMPTS}: " +
                        if (ctx.wake == WakeStrategy.TOUCH_PROVIDER) "provider replied=$delivered (the app's own bind takes this host)"
                        else "provider replied=$delivered (not proof the app took it)")
                    if (watch.deliveryExhausted) AppLogger.w(TAG, "No more re-deliveries; this daemon will finish the recording when the call ends")
                }
                OrphanWatch.Action.NONE -> Unit
            }
            runCatching { Thread.sleep(WATCH_TICK_MS) }
        }
    }

    /** The audio service, resolved once per watch (no reflection lookups per tick). */
    internal class AudioProbe {
        private val service: Any? = runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "audio") as? IBinder
            binder?.let { Class.forName("android.media.IAudioService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, it) }
        }.getOrNull()
        private val methodCache = HashMap<String, java.lang.reflect.Method?>()

        /** getMethod once per class and name (the sampler reads every config on every tick). */
        private fun method(c: Class<*>, name: String): java.lang.reflect.Method? =
            methodCache.getOrPut(c.name + "#" + name) { try { c.getMethod(name) } catch (e: NoSuchMethodException) { null } }

        private val getMode = runCatching { service?.javaClass?.getMethod("getMode") }.getOrNull()
        private val getPlayback = runCatching { service?.javaClass?.getMethod("getActivePlaybackConfigurations") }.getOrNull()

        /** The audio mode (the app-call truth; the telephony call state lies during VoIP), or null. */
        fun mode(): Int? = runCatching { getMode?.invoke(service) as? Int }.getOrNull()

        private val getRecording = runCatching { service?.javaClass?.getMethod("getActiveRecordingConfigurations") }.getOrNull()

        /** True when the shell cannot see which uid owns each recording configuration. */
        @Volatile var uidsHidden = false
        val recordingProbeAbsent: Boolean get() = service == null || getRecording == null || uidsHidden

        /**
         * Whether a VOICE_COMMUNICATION recorder is active under a uid other than the daemon's own (a LINE/WhatsApp call on
         * hold or muted keeps its mic open). Null = unreadable.
         */
        fun foreignVoiceCommRecorderActive(): Boolean? = runCatching {
            val list = getRecording?.invoke(service) as? List<*> ?: return@runCatching null
            val own = android.os.Process.myUid()
            list.filterNotNull().any { config ->
                val source = method(config.javaClass, "getClientAudioSource")?.invoke(config) as? Int
                val uid = method(config.javaClass, "getClientUid")?.invoke(config) as? Int
                // No visible uid (missing method, or -1): every recorder would look foreign. The probe is dropped instead.
                if (uid == null || uid < 0) { uidsHidden = true; return@any false }
                source == SOURCE_VOICE_COMMUNICATION && uid != own
            }
        }.getOrNull()

        /** Whether any VOICE_COMMUNICATION track is playing: a VoIP call whose audio mode dipped to NORMAL. Null = unreadable. */
        fun voiceCommPlaybackActive(): Boolean? = runCatching {
            val list = getPlayback?.invoke(service) as? List<*> ?: return@runCatching null
            list.filterNotNull().any { config ->
                val attrs = method(config.javaClass, "getAudioAttributes")?.invoke(config)
                val usage = attrs?.let { method(it.javaClass, "getUsage")?.invoke(it) } as? Int
                val active = runCatching { method(config.javaClass, "isActive")?.invoke(config) as? Boolean }.getOrNull() ?: true
                usage == USAGE_VOICE_COMMUNICATION && active
            }
        }.getOrNull()

        /** The active recordings as (uid, audio source) facts for the direct capture's managed-call witness; null when unreadable. A uid that cannot be read is -1. */
        fun recordingFacts(): List<com.baba.callvault.server.callwatch.ManagedCallWitness.AudioFact>? = runCatching {
            val list = getRecording?.invoke(service) as? List<*> ?: return@runCatching null
            list.filterNotNull().map { config ->
                val source = method(config.javaClass, "getClientAudioSource")?.invoke(config) as? Int ?: -1
                val uid = method(config.javaClass, "getClientUid")?.invoke(config) as? Int ?: -1
                com.baba.callvault.server.callwatch.ManagedCallWitness.AudioFact(uid, source)
            }
        }.getOrNull()

        /** The active playback configurations as (uid, usage, active) facts for the same witness; null when unreadable. A uid that cannot be read is -1. */
        fun playbackFacts(): List<com.baba.callvault.server.callwatch.ManagedCallWitness.AudioFact>? = runCatching {
            val list = getPlayback?.invoke(service) as? List<*> ?: return@runCatching null
            list.filterNotNull().map { config ->
                val attrs = method(config.javaClass, "getAudioAttributes")?.invoke(config)
                val usage = attrs?.let { method(it.javaClass, "getUsage")?.invoke(it) } as? Int ?: -1
                val uid = method(config.javaClass, "getClientUid")?.invoke(config) as? Int ?: -1
                val active = runCatching { method(config.javaClass, "isActive")?.invoke(config) as? Boolean }.getOrNull() ?: true
                com.baba.callvault.server.callwatch.ManagedCallWitness.AudioFact(uid, usage, active)
            }
        }.getOrNull()
    }

    /** The ITelecomService binder proxy the shell may read, or null when it cannot be had (shared with the call watch's carrier signals). */
    internal fun telecomService(): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "telecom") as? IBinder
        binder?.let { Class.forName("com.android.internal.telecom.ITelecomService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, it) }
    }.getOrNull()

    /** Telecom's own "a call is up" flag, read through ITelecomService (the shell may read it). */
    internal class TelecomProbe {
        private val service: Any? = telecomService()
        private val isInCall = runCatching {
            service?.javaClass?.methods?.firstOrNull { m -> m.name == "isInCall" && m.parameterTypes.all { it == String::class.java } }
        }.getOrNull()

        val absent: Boolean get() = service == null || isInCall == null

        /** Null = unreadable. The calling package is the shell's own; the feature id (API 30+) is null. */
        fun isInCall(): Boolean? = runCatching {
            val m = isInCall ?: return@runCatching null
            val args = Array<Any?>(m.parameterTypes.size) { if (it == 0) "com.android.shell" else null }
            m.invoke(service, *args) as? Boolean
        }.getOrNull()
    }

    /** The app's own package name, from the provider's registration; null when it cannot be read. */
    private fun appPackage(authority: String): String? = runCatching {
        val info = resolveProvider(packageManager(), authority)
        info.javaClass.getField("packageName").get(info) as String
    }.getOrNull()

    /** Whether the app's package is in the stopped state (force-stopped), or null when that cannot be read. */
    private fun isAppStopped(authority: String): Boolean? = runCatching {
        val pm = packageManager()
        val info = resolveProvider(pm, authority)
        val pkg = info.javaClass.getField("packageName").get(info) as String
        pm.javaClass.methods.firstOrNull { it.name == "isPackageStoppedForUser" && it.parameterTypes.size == 2 }
            ?.let { return@runCatching it.invoke(pm, pkg, 0) as? Boolean }
        val appInfo = info.javaClass.getField("applicationInfo").get(info)
        val flags = appInfo?.javaClass?.getField("flags")?.getInt(appInfo) ?: return@runCatching null
        // The provider's applicationInfo is read now, so its stopped bit is current.
        (flags and AppDeathRedelivery.FLAG_STOPPED) != 0
    }.onFailure { AppLogger.w(TAG, "Could not read the app's stopped state: ${it.message}") }.getOrNull()

    /** Keeps the observer from being collected: the activity manager only holds a weak reference to our side. */
    @Volatile
    private var observer: Binder? = null

    /**
     * Starts watching. Returns whether the observer was registered; the outcome is logged either way, so the log
     * says whether this daemon can hand its binder over again.
     */
    fun register(binder: IBinder, authority: String, apkPath: String, isRecording: () -> Boolean, stopRecording: () -> Unit): Boolean = try {
        startDeathWatch(binder, authority, apkPath, isRecording, stopRecording)
        registerUidObserver(binder, authority, apkPath).also { com.baba.callvault.server.callwatch.CallWatchSignals.uidObserver(it) }
    } catch (t: Throwable) {
        AppLogger.w(TAG, "Cannot watch the app: ${t.message}", t)
        false
    }

    /**
     * The Shizuku host's owner watch (W3-G05 §4.1, #397): the same death watch and orphan watch, woken by a provider touch instead of a
     * hand-over, and no uid observer (a re-delivery the app would refuse in Shizuku mode). STUB (RED): registers nothing yet.
     */
    fun registerShizukuHost(binder: IBinder, authority: String, apkPath: String, isRecording: () -> Boolean, stopRecording: () -> Unit): Boolean = try {
        startDeathWatch(binder, authority, apkPath, isRecording, stopRecording, WakeStrategy.TOUCH_PROVIDER)
        val touch = OwnerWatchTouch(
            isAppStopped = { isAppStopped(authority) },
            touch = { BinderDelivery.touchProvider(authority) },
            post = { job -> worker.execute(job) },
            say = { AppLogger.i(TAG, it) },
        )
        ownerTouch = touch
        // The app just bound this host, so it is running: learn its provider binder now, not at the first client call.
        touch.request()
        true
    } catch (t: Throwable) {
        AppLogger.w(TAG, "Cannot watch the app from the Shizuku host: ${t.message}", t)
        false
    }

    private fun registerUidObserver(binder: IBinder, authority: String, apkPath: String): Boolean = try {
        val appUid = resolveAppUid(authority)
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
            ?: error("ActivityManager.getService() returned null")
        val activeCode = runCatching {
            Class.forName("$OBSERVER_DESCRIPTOR\$Stub").getDeclaredField("TRANSACTION_onUidActive")
                .apply { isAccessible = true }.getInt(null)
        }.onFailure { AppLogger.w(TAG, "Cannot resolve the onUidActive transaction code; any observer call counts: ${it.message}") }
            .getOrNull()
        val observerBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                // Only onUidActive(int uid) is subscribed, and every IUidObserver call starts with the uid.
                return try {
                    data.enforceInterface(OBSERVER_DESCRIPTOR)
                    val uid = data.readInt()
                    val isActive = AppDeathRedelivery.isActiveTransaction(code, activeCode)
                    // Other apps' uids are not logged; ours, or a code that is not "active", is.
                    if (uid == appUid || !isActive) AppLogger.i(TAG, "uid observer call: code=$code uid=$uid (active code=$activeCode)")
                    if (isActive && uid == appUid) onAppActive(binder, authority, apkPath)
                    true
                } catch (t: Throwable) {
                    AppLogger.w(TAG, "uid observer call ignored: ${t.message}")
                    super.onTransact(code, data, reply, flags)
                }
            }
        }
        val observerType = Class.forName(OBSERVER_DESCRIPTOR)
        // The activity manager's proxy only asks the argument for asBinder(), so a Proxy of the interface will do.
        val observerProxy = Proxy.newProxyInstance(observerType.classLoader, arrayOf(observerType)) { _, method, _ ->
            if (method.name == "asBinder") observerBinder else null
        }
        val flags = runCatching { Class.forName("android.app.ActivityManager").getField("UID_OBSERVER_ACTIVE").getInt(null) }
            .getOrDefault(UID_OBSERVER_ACTIVE_FALLBACK)
        val register = am.javaClass.methods.firstOrNull { it.name == "registerUidObserver" && it.parameterTypes.size == 4 }
            ?: error("registerUidObserver(IUidObserver,int,int,String) not found")
        register.invoke(am, observerProxy, flags, NO_CUTPOINT, "com.android.shell")
        observer = observerBinder
        AppLogger.i(TAG, "Will hand the binder to the app again whenever its process starts (uid=$appUid)")
        true
    } catch (t: Throwable) {
        AppLogger.w(TAG, "Cannot watch for the app's process start; after the app is stopped this recorder cannot be reused: ${t.message}", t)
        false
    }

    private fun onAppActive(binder: IBinder, authority: String, apkPath: String) {
        // r4 M1: stamped BEFORE the echo filter, so a real start right after a wake still counts as a sign of the app.
        com.baba.callvault.server.callwatch.CallWatchSignals.appSign()
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSentAt < ECHO_WINDOW_MS) return
        lastSentAt = now
        worker.execute {
            val ok = runCatching { BinderDelivery.redeliverBinderToApp(binder, authority, apkPath) }.getOrDefault(false)
            AppLogger.i(TAG, "App process started: handed the binder over again, delivered=$ok")
        }
    }

    /** The uid of the app that owns [authority], from the package manager: the one uid whose start we care about. */
    private fun resolveAppUid(authority: String): Int {
        val info = resolveProvider(packageManager(), authority)
        val appInfo = info.javaClass.getField("applicationInfo").get(info) ?: error("provider has no applicationInfo")
        return appInfo.javaClass.getField("uid").getInt(appInfo)
    }

    /** The package manager binder for the call watch's installed / stopped reads (design 2026-12-10 §5.4 step 3). */
    internal fun packageManagerForWatch(): Any = packageManager()

    /** A system service binder by name, or null (the call watch's registrar reads `telephony.registry` and `isub` through it). */
    internal fun systemService(name: String): IBinder? {
        val serviceManager = Class.forName("android.os.ServiceManager")
        return serviceManager.getMethod("getService", String::class.java).invoke(null, name) as? IBinder
    }

    private fun packageManager(): Any {
        val pmBinder = systemService("package") ?: error("no package service")
        return Class.forName("android.content.pm.IPackageManager\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, pmBinder) ?: error("no package manager")
    }

    private fun resolveProvider(pm: Any, authority: String): Any {
        val resolve = pm.javaClass.methods.firstOrNull { it.name == "resolveContentProvider" && it.parameterTypes.size == 3 }
            ?: error("resolveContentProvider not found")
        // The flags argument is an int up to Android 12 and a long from 13.
        val flags: Any = if (resolve.parameterTypes[1] == java.lang.Long.TYPE) 0L else 0
        return resolve.invoke(pm, authority, flags, 0) ?: error("no provider for $authority")
    }

    private const val WATCH_TICK_MS = 1_000L

    /** Process ids of recent callers kept for the exit-record match. */
    private const val MAX_CLIENT_PIDS = 6

    /** An idle death's waits check for a newer death at this gap. */
    private const val IDLE_SLICE_MS = 1_000L

    /** Episode sampling runs through every recording (not only after an app death), at the watch's 1 s rate (a tap on Call again after a drop can be a 1 s gap), only for app calls (the battery cost). */
    private const val EPISODE_TICK_MS = 1_000L
    private const val USAGE_VOICE_COMMUNICATION = 2
    private const val SOURCE_VOICE_COMMUNICATION = 7
}
