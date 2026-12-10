/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import android.net.LocalServerSocket
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.baba.callvault.server.IdleDeathReturn
import com.baba.callvault.server.StoppedReturnPolicy
import java.io.File

/**
 * The recorder's call watch (design 2026-12-10 §5): the AIDL slots, the single-owner lock, the registration and the dump around the pure
 * [CallWatch]. Nothing runs until the app's first [arm] (the kill switch is app-side: with it off the app never arms, so this host
 * registers nothing). Slice 1: calls are counted, never captured.
 */
class CallWatchHost(
    private val mode: WatchHostMode,
    private val appPackage: String,
    private val pm: () -> Any,
    private val sdk: Int = android.os.Build.VERSION.SDK_INT,
    /** The recorder's shared latch is held (any capture: the app's, or the watch's own). */
    private val recorderBusy: () -> Boolean,
    /**
     * The recorder's own start (latch claim + startWithFallback); the finish id, or null when the latch was busy or the start refused.
     * [StartResult] is called once from the capture worker when the posted start has run (review H4): ok, or failed with its route.
     */
    private val startCapture: (source: String, codec: String, bitRate: Int, out: ParcelFileDescriptor, journal: ParcelFileDescriptor, onResult: StartResult) -> Long? =
        { _, _, _, _, _, _ -> null },
    /** The recorder's synchronous capture stop (never the legacy AIDL stop, which refuses a watch session). */
    private val stopCapture: () -> Unit = {},
) : CallWatchPort, CallWatchSignals.Listener {

    val log = CallWatchLog(echo = { com.baba.callvault.utils.AppLogger.i(TAG, it) })
    private val env = object : WatchEnv {
        override fun elapsed() = android.os.SystemClock.elapsedRealtime()
        override fun wall() = System.currentTimeMillis()
        override fun pkg() = PkgProbe.read(pm, appPackage, ownApk())
        override fun isStopped() = PkgProbe.stopped(pm, appPackage)
        override fun mainRunning() = IdleDeathReturn.ProcessList.mainRunning(appPackage)
        override fun recorderBusy() = this@CallWatchHost.recorderBusy()
    }
    private val spares = CallWatchSpareSet(log)
    @Volatile private var policyNow: CallWatchPolicy? = null
    private val capture = object : WatchCapture {
        override val enabled = true
        override fun start(sessionId: String, incoming: Boolean?, flags: Set<String>): WatchCapture.Claim {
            val p = policyNow ?: return failed("no_policy")
            val spare = spares.take(sessionId) ?: return WatchCapture.Claim.NO_SPARE
            if (recorderBusy()) { spares.giveBack(spare); return WatchCapture.Claim.APP_OWNS }
            // A capture always starts on an empty file: a truncate that fails would leave older bytes past the new end, so it stops here.
            try { java.io.FileOutputStream(spare.audio.fileDescriptor).channel.truncate(0) } catch (e: Exception) {
                spares.giveBack(spare); return failed("truncate_${e.javaClass.simpleName}")
            }
            if (!spares.resetJournal(spare)) log.add("CW_START journal_reset=failed")
            var out: ParcelFileDescriptor? = null
            var journal: ParcelFileDescriptor? = null
            val t0 = env.elapsed()
            val started = try {
                out = spare.audio.dup()
                journal = spare.journal.dup()
                startCapture(p.source, p.codec, p.bitRate, out, journal) { ok, route -> onStartResult(sessionId, ok, route, env.elapsed() - t0) }
            } catch (e: Exception) {
                log.add("CW_START result=failed why=${if (out == null || journal == null) "dup" else "start"}_${e.javaClass.simpleName}")
                null
            }
            if (started == null) {
                // The recorder closes what it was handed only on its own paths; both dups are closed here on every refusal (closing twice is a no-op).
                runCatching { out?.close() }
                runCatching { journal?.close() }
                spares.giveBack(spare)
                return if (recorderBusy()) WatchCapture.Claim.APP_OWNS else failed("refused")
            }
            spares.markLive(spare)
            spares.writeFacts(sessionId, mapOf("codec" to p.codec))
            startTicker()
            return WatchCapture.Claim.STARTED
        }
        override fun stop(sessionId: String, cause: String) {
            runCatching { stopCapture() }.onFailure { log.add("CW_STOP threw=${it.javaClass.simpleName}") }
            spares.markEnded(sessionId)
            PostCallWake.schedule(log) { env.mainRunning() == true }
        }
        override fun note(sessionId: String, facts: Map<String, String>) = spares.writeFacts(sessionId, facts)
    }

    private fun failed(why: String): WatchCapture.Claim {
        log.add("CW_START result=failed why=${why.filter { it.isLetterOrDigit() || it == '_' }.take(40)}")
        return WatchCapture.Claim.FAILED
    }

    /**
     * Review H4: called from the capture worker. A failed start is handed to the core on a short thread of its own (never under the
     * worker: the core may be in a synchronous stop that waits on the worker), and its spare is made empty and ARMED again.
     */
    private fun onStartResult(sessionId: String, ok: Boolean, route: String, ms: Long) {
        val path = route.filter { it.isLetterOrDigit() || it == '_' }.take(24).ifEmpty { "none" }
        if (ok) { log.add("CW_START result=ok path=$path start_ms=$ms"); return }
        Thread({
            core.onCaptureFailed(sessionId, "worker_$path")
            spares.revertFailed(sessionId)
            log.add("CW_START result=failed path=$path start_ms=$ms")
        }, "cv-callwatch-startfail").apply { isDaemon = true; start() }
    }

    private val core = CallWatch(env, { CallWatchSupport.cell(mode, sdk) }, log, capture, { spares.nextId() ?: "0" })
    private val audio by lazy { CarrierSignals() }
    @Volatile private var ticker: Thread? = null

    init {
        // The ticker sleeps a minute while a session records; ENDING must be polled every second from its start (35 s quiet rule).
        core.onEnding = { ticker?.interrupt() }
    }

    /** One thread while a session lives: once a second while ENDING, every [RECORDING_TICK_MS] while it records (backstop and 4 h cap). */
    private fun startTicker() {
        if (ticker?.isAlive == true) return
        ticker = Thread({
            while (core.liveSession() != null) {
                runCatching { audio.read(withVoip = core.ending()).let { r -> core.tick(r.mode, r.telecomUp, voipCall = r.voipCall) } }
                    .onFailure { log.add("CW_END tick_threw=${it.javaClass.simpleName}") }
                runCatching { Thread.sleep(if (core.ending()) CarrierEndRule.POLL_MS else RECORDING_TICK_MS) }
            }
            runCatching { afterSessionEnded() }.onFailure { log.add("CW_DISARM deferred_threw=${it.javaClass.simpleName}") }
        }, "cv-callwatch-tick").apply { isDaemon = true; start() }
    }
    private val registrar = CallWatchRegistrar({ push, initial -> core.onPush(push, initial) }, log)
    private var lock: LocalServerSocket? = null

    @Synchronized
    override fun arm(spares: Array<ParcelFileDescriptor>?, policy: String?): String {
        val p = CallWatchPolicy.parse(policy)
        if (p == null) {
            spares?.forEach { runCatching { it.close() } }
            return refuse("policy")
        }
        val spareCount = this.spares.replaceUnused(spares.orEmpty())
        policyNow = p
        pendingDisarm = null // armed again: a disarm deferred for a live session is withdrawn (the registration it kept is the one in use)
        if (!takeLock()) {
            log.add("CW_LOCK busy")
            return CallWatchWire.LOCK_BUSY
        }
        val visible = procVisibleSelfTest(android.os.Binder.getCallingPid())
        core.setUidObserver(CallWatchSignals.uidObserverOk)
        core.arm(p, spareCount, visible)
        CallWatchSignals.listener = this
        val reg = registrar.register(sdk)
        log.add("CW_SWITCH on watch=$reg cell=${CallWatchSupport.cell(mode, sdk).cell.name}")
        return CallWatchWire.OK
    }

    /**
     * Turning the switch off (§5.18, review M2) leaves a live watch session to end itself: the registration, the signals and the lock stay
     * until it has ended (so its IDLE still ends it), then go ([afterSessionEnded]). Any other disarm (recording off §5.6, an update) stops
     * the live session by its own id at once.
     */
    @Synchronized
    override fun disarm(why: String?): String {
        val w = (why ?: "app").filter { it.isLetterOrDigit() || it == '_' }.take(16)
        policyNow = null
        if (core.disarm(w, keepLive = w == SWITCH_OFF)) {
            pendingDisarm = w
            return CallWatchWire.OK
        }
        pendingDisarm = null
        finishDisarm(w)
        return CallWatchWire.OK
    }

    /** A disarm kept for a live session ([disarm]), finished once that session has ended, unless the app armed again since. */
    @Volatile private var pendingDisarm: String? = null

    @Synchronized
    private fun afterSessionEnded() {
        val w = pendingDisarm ?: return
        if (core.liveSession() != null || core.isArmed()) return
        pendingDisarm = null
        finishDisarm(w)
        log.add("CW_DISARM deferred=done")
    }

    private fun finishDisarm(w: String) {
        registrar.unregister(w)
        CallWatchSignals.listener = null
        releaseLock()
        if (w == SWITCH_OFF) log.add("CW_SWITCH off")
    }

    override fun startRecording3(callKey: Long, legacyStart: () -> Long?): String {
        // §5.4 "App side": the race where a watch session went live between the app's settle and this start; an ENDING one is a past
        // call (§5.5 new-edge rule): the watch ends its own session first, then the app's start runs.
        core.liveSession()?.let { s ->
            if (s.state != CallWatchSessions.State.ENDING) return "${CallWatchWire.WATCH_HAS_IT}:${s.id}"
            core.stopOwn(s.id, "new_edge")
        }
        val id = legacyStart() ?: return CallWatchWire.BUSY
        core.onAppSession()
        return "${CallWatchWire.STARTED}:$id"
    }

    override fun onAppSession() = core.onAppSession()

    override fun ownsCapture(): Boolean = core.liveSession() != null

    /**
     * §5.5 (r2 H1): with no live watch session a stop by id is the app's own stop (today's). With one, only its own id stops it; any other
     * id is refused and logged, never a stop of the watch's capture.
     */
    override fun stopRecording2(sessionId: String?, legacyStop: () -> Unit): String {
        val live = core.liveSession()
        if (live == null) {
            legacyStop()
            return CallWatchWire.STOPPED
        }
        if (sessionId == live.id && core.stopOwn(live.id, "app_stop")) return CallWatchWire.STOPPED
        log.add("CW_STOP refused owner=recorder by=id")
        return CallWatchWire.REFUSED_PREFIX + "owner"
    }

    override fun refusesLegacyStop(): Boolean {
        if (core.liveSession() == null) return false
        log.add("CW_STOP refused owner=recorder by=legacy")
        return true
    }

    override fun noteCallDecision(callKey: Long, decision: String?) = core.noteDecision(AppDecision.parse(decision))
    override fun sessions(): String = CallWatchSessions.encode(core.sessions())
    override fun adopt(id: String?): Bundle = spares.adopt(id, live = core.liveSession()?.id, discarded = id != null && core.isDiscarded(id))
    /**
     * Two meanings by the session's state (§5.4, §5.7 step 5): a LIVE session is the app's late SKIP (stopped, marked `discard`); an ENDED
     * spare the app was handed is its confirm that it took the recording (review H6): only then the recorder forgets it.
     */
    override fun discard(id: String?): String {
        if (id == null) return CallWatchWire.NOT_RUNNING
        if (core.discard(id)) return CallWatchWire.STOPPED
        if (!spares.release(id)) return CallWatchWire.NOT_RUNNING
        core.forgetEnded(id)
        return CallWatchWire.RELEASED
    }
    override fun spares(): String = spares.listWire()

    override fun dump(key: String): String? = when (key) {
        CallWatchDump.KEY -> CallWatchDump.encode(watchState(), registrar.since, registrar.regsField, com.baba.callvault.server.RecorderServiceImpl.RECORDER_API_LEVEL,
            if (lock != null) "held" else "free", core.snapshot())
        CallWatchDump.LOG_KEY -> log.snapshot().joinToString("\n")
        else -> null
    }

    private fun watchState(): String = when {
        lock == null && core.isArmed() -> "OFF(lock)"
        !core.isArmed() -> "OFF(not_armed)"
        else -> registrar.state
    }

    // ---- signals from the app watch ----
    override fun onAppDied() = core.onAppDied()
    override fun onDeathVerdict(verdict: StoppedReturnPolicy.Verdict?) {
        core.onDeathVerdict(verdict)
        log.add("CW_DEATH verdict=${verdict?.name ?: "none"}")
    }
    override fun onAppSign() = core.onAppSign()
    override fun onUidObserver(ok: Boolean) = core.setUidObserver(ok)

    private fun refuse(why: String): String {
        log.add("CW_ARM refused=$why")
        return CallWatchWire.REFUSED_PREFIX + why
    }

    /** §5.4 (r2 H6): an abstract unix socket is the single-owner lock; the kernel frees it when the holder dies. */
    private fun takeLock(): Boolean {
        if (lock != null) return true
        return try {
            lock = LocalServerSocket("callvault.callwatch.${android.os.Process.myUid() / PER_USER_RANGE}")
            log.add("CW_LOCK held")
            true
        } catch (e: java.io.IOException) {
            false
        }
    }

    private fun releaseLock() {
        runCatching { lock?.close() }
        lock = null
    }

    /** r4 M1: the caller (the app, alive now) must be listed in /proc with its own name, or a "false" from the process list is not trusted. */
    private fun procVisibleSelfTest(callerPid: Int): Boolean = runCatching {
        File("/proc/$callerPid/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8) == appPackage
    }.getOrDefault(false)

    private fun ownApk(): String? = System.getProperty("java.class.path")?.split(':')?.firstOrNull { it.endsWith(".apk") }

    companion object {
        private const val TAG = "CV:CallWatch"
        const val FDS_PER_SPARE = 3
        private const val RECORDING_TICK_MS = 60_000L
        private const val PER_USER_RANGE = 100_000
        private const val SWITCH_OFF = "switch_off"
    }
}

/** The capture worker's answer for one watch start (review H4): ok, or failed, with the route word. */
typealias StartResult = (ok: Boolean, route: String) -> Unit

/** §5.4 step 3 (r2 H5, r4 L1): the installed and stopped reads, from the package manager, never from the APK path alone. */
object PkgProbe {
    fun read(pm: () -> Any, pkg: String, ownApk: String?): PkgState = try {
        val p = pm()
        val m = p.javaClass.methods.firstOrNull {
            it.name == "getApplicationInfo" && it.parameterTypes.size == 3 && it.parameterTypes[0] == String::class.java &&
                (it.parameterTypes[1] == java.lang.Long.TYPE || it.parameterTypes[1] == Integer.TYPE)
        }
        if (m == null) PkgState.UNREADABLE
        else {
            val flags: Any = if (m.parameterTypes[1] == java.lang.Long.TYPE) 0L else 0
            val info = m.invoke(p, pkg, flags, 0)
            when {
                info == null -> PkgState.UNINSTALLED
                ownApk != null && !java.nio.file.Files.exists(java.nio.file.Paths.get(ownApk)) -> PkgState.APK_MOVED
                else -> PkgState.PRESENT
            }
        }
    } catch (t: Throwable) {
        PkgState.UNREADABLE
    }

    fun stopped(pm: () -> Any, pkg: String): Boolean? = runCatching {
        val p = pm()
        p.javaClass.methods.firstOrNull { it.name == "isPackageStoppedForUser" && it.parameterTypes.size == 2 }?.invoke(p, pkg, 0) as? Boolean
    }.getOrNull()
}
