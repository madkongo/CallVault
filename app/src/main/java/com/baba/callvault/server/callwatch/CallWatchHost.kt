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
    /** The recorder's shared latch is held (any capture: the app's, or later the watch's own). */
    private val recorderBusy: () -> Boolean,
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
    private val core = CallWatch(env, { CallWatchSupport.cell(mode, sdk) }, log)
    private val registrar = CallWatchRegistrar({ push, initial -> core.onPush(push, initial) }, log)
    private var lock: LocalServerSocket? = null

    @Synchronized
    override fun arm(spares: Array<ParcelFileDescriptor>?, policy: String?): String {
        val spareCount = (spares?.size ?: 0) / FDS_PER_SPARE
        // Slice 1 keeps no spare: nothing is captured, so the fds are closed at once.
        spares?.forEach { runCatching { it.close() } }
        val p = CallWatchPolicy.parse(policy) ?: return refuse("policy")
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

    @Synchronized
    override fun disarm(why: String?): String {
        val w = (why ?: "app").filter { it.isLetterOrDigit() || it == '_' }.take(16)
        core.disarm(w)
        registrar.unregister(w)
        CallWatchSignals.listener = null
        releaseLock()
        if (w == "switch_off") log.add("CW_SWITCH off")
        return CallWatchWire.OK
    }

    override fun startRecording3(callKey: Long, legacyStart: () -> Long?): String {
        // §5.4 "App side": the race where a watch session went live between the app's settle and this start.
        core.liveSession()?.let { return "${CallWatchWire.WATCH_HAS_IT}:${it.id}" }
        val id = legacyStart() ?: return CallWatchWire.BUSY
        core.onAppSession()
        return "${CallWatchWire.STARTED}:$id"
    }

    override fun onAppSession() = core.onAppSession()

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
    override fun adopt(id: String?): Bundle = Bundle().apply { putString(CallWatchWire.KEY_REFUSED, "unknown") }
    override fun discard(id: String?): String = if (id != null && core.discard(id)) CallWatchWire.STOPPED else CallWatchWire.NOT_RUNNING
    override fun spares(): String = "v1;ids="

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
        private const val PER_USER_RANGE = 100_000
    }
}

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
