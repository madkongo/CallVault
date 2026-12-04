/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.server

import com.baba.callvault.integrations.adb.SwitchLog
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import kotlinx.coroutines.asExecutor
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.templates.ShizukuLines
import com.baba.callvault.utils.safelog.templates.SwitchLines

/**
 * Starts the recorder through a Shizuku server instead of our own embedded ADB.
 *
 * The app-side mirror of [RecorderBinderProvider]: where that one *receives* a binder our daemon pushes,
 * this one asks Shizuku to start [RecorderUserService] and takes the binder Shizuku hands back. Both end
 * at [RecorderConnection.onBinderReceived], and nothing downstream can tell which ran.
 *
 * **Works with every Shizuku variant.** Stock Shizuku, Sui and the community forks all speak the same
 * API and the same `API_V23` permission, so none of this is variant-specific — and nothing here should
 * ever become so. What they do *not* share is a package name: see [managerPackage].
 *
 * Nothing in this object throws: a phone without Shizuku, with Shizuku stopped, or with permission
 * denied is an ordinary state for a feature that is off by default, not an error to propagate.
 */
object ShizukuBackend {

    /** What stock Shizuku is called. Only a fallback — a Shizuku may answer to any name, or none. */
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /**
     * The permissions a Shizuku manager *declares*, which is what identifies one.
     *
     * Permissions live in a global namespace and are not filtered the way packages are, so this finds
     * a Shizuku that a fixed package name cannot: a fork's stealth mode reinstalls Shizuku under a
     * random package name (it rewrites only the manifest's package and its provider authorities —
     * the permission it declares is untouched), and a package hidden from enumeration stays findable
     * this way too. Both names are tried because Shizuku+ declares its own and merely *requests* the
     * stock one; the stock name is first so an install that has both resolves the way it always did.
     */
    private val MANAGER_PERMISSIONS = listOf(
        ShizukuProvider.PERMISSION,
        "af.shizuku.plus.permission.API_V23",
    )

    /** Request code for [requestPermission]; only has to be unique within the app. */
    const val PERMISSION_REQUEST_CODE = 5713

    /** Kept so the same args can unbind what they bound — Shizuku matches services by their args. */
    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(BuildConfigPackage.name, RecorderUserService::class.java.name))
            // Outlives the app process. The recorder must be up when a call arrives, which is often
            // long after anyone last opened CallVault — and Shizuku restarts a daemon service itself,
            // which is precisely the persistence our own daemon has to fight for.
            .daemon(true)
            .processNameSuffix("recorder")
            .version(SERVICE_VERSION)
    }

    /**
     * The app's own versionCode, which is what ShizuCallRecorder uses and what this must be.
     *
     * Shizuku kills and restarts a user service whose version differs from the running one, so tying
     * this to the app version makes **every app update restart the service**. A hardcoded constant does
     * not, and that is not a tidiness point — it cost a silent empty recording on a real call:
     *
     * A `daemon(true)` service outlives the app, including across an update. An update moves the APK to
     * a new hashed directory, so the surviving service was still holding the OLD path; when direct
     * capture failed and it reached for the scrcpy jar, `ZipFile` threw on a file that no longer existed,
     * both capture paths were gone, and the call recorded nothing while every layer reported success.
     */
    private val SERVICE_VERSION = com.baba.callvault.BuildConfig.VERSION_CODE

    @Volatile private var connection: ServiceConnection? = null

    /** The app context, for the delivery rule's saved-mode read and its always-on line. Set by [attach] before any bind. */
    @Volatile private var appContext: Context? = null

    /** Called by [RecorderBackend.ensureRunning], which every bind follows (W3-G05 §15.1). */
    fun attach(context: Context) {
        // Only records the context: no lock, no disk. The caller may be the main thread at app start, and the bind lock can be held for
        // seconds by a cold start's bind. The saved debt is read by the first bind, stop or start, which hold the lock already.
        appContext = context.applicationContext ?: context
    }

    /** The saved mode as the delivery rule needs it: null when it cannot be read (no context yet, or the read threw). */
    private fun savedModeIsShizuku(): Boolean? = appContext?.let { savedMode(it) }?.needsShizuku

    /** The recorder binder the current [connection] delivered, if it has; see [ShizukuBinding]. */
    @Volatile private var delivered: IBinder? = null

    /** When the current [connection] was asked for, on the elapsed-realtime clock. */
    @Volatile private var boundAtMs = 0L

    /**
     * The package name of the Shizuku manager on this phone, or null when none can be found.
     *
     * Resolved from [MANAGER_PERMISSIONS] rather than from a hardcoded name, because the name is not
     * dependable: stealth mode renames it, and Sui installs no manager app at all. The fixed name is
     * kept only as a fallback, for a ROM that refuses the permission lookup.
     *
     * Null is never on its own a reason to give up on Shizuku — a running server answers [isRunning]
     * regardless, and that is what [ShizukuStatus.of] asks first.
     */
    fun managerPackage(context: Context): String? =
        MANAGER_PERMISSIONS.firstNotNullOfOrNull { permissionOwner(context, it) }
            ?: SHIZUKU_PACKAGE.takeIf { isPackageInstalled(context, it) }

    /**
     * Every installed package that could be the Shizuku manager (W3-G13 §4.3): the owners of both permissions plus the stock name
     * when installed, at most three, with the install dir the package manager reports. Detected by permission, never by one name.
     * The app itself is never a candidate. A package the package manager will not describe has no dir and so can never be proven.
     */
    internal fun managerInstalls(context: Context): List<com.baba.callvault.integrations.adb.ManagerInstall> {
        val own = OwnProcessNames(BuildConfigPackage.name)
        val names = (MANAGER_PERMISSIONS.mapNotNull { permissionOwner(context, it) } +
            listOfNotNull(SHIZUKU_PACKAGE.takeIf { isPackageInstalled(context, it) })).distinct().take(MAX_MANAGER_CANDIDATES)
        return names.mapNotNull { name ->
            val info = runCatching { context.packageManager.getApplicationInfo(name, 0) }.getOrNull() ?: return@mapNotNull null
            if (info.sourceDir?.let(own::isOwnApkPath) == true) return@mapNotNull null
            com.baba.callvault.integrations.adb.ManagerInstall(name, info.sourceDir, info.nativeLibraryDir)
        }
    }

    private const val MAX_MANAGER_CANDIDATES = 3

    /** Which package declares [permission], or null when no installed app declares it. */
    private fun permissionOwner(context: Context, permission: String): String? = runCatching {
        context.packageManager.getPermissionInfo(permission, 0).packageName?.takeUnless { it.isBlank() }
    }.getOrNull()

    private fun isPackageInstalled(context: Context, packageName: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    }.getOrDefault(false)

    /** Whether a Shizuku app is installed at all. Says nothing about whether it is running. */
    fun isInstalled(context: Context): Boolean = managerPackage(context) != null

    /** Whether a Shizuku server is running right now and reachable. */
    fun isRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** The ping runs INSIDE the bounded read: a hung server (kill -STOP) must not stall the caller's thread (BabApps #505 limits). */
    private val identityProbe = ShizukuIdentityProbe(PROBE_TIMEOUT_MS) {
        if (!isRunning()) NO_SERVER else "uid=${Shizuku.getUid()} version=${Shizuku.getVersion()}"
    }

    internal const val NO_SERVER = "no server"

    /**
     * Whether a server answers and, if so, which one: `uid` (2000 = adbd-hosted shell server, 0 = root/Sui) and API
     * `version`, for the always-on revival log (#413). Bounded, ping included; every failure is spelled out. Never throws.
     * A server that does not answer in time, or whose earlier read is still hung, is `hung = true` with `answers = true` and the words: UNKNOWN, never gone (every caller keeps the server's veto).
     */
    fun probe(): com.baba.callvault.integrations.adb.ShizukuProbe = probeFrom(identityProbe)

    internal fun probeFrom(probe: ShizukuIdentityProbe): com.baba.callvault.integrations.adb.ShizukuProbe {
        val read = probe.read()
        return when {
            read == NO_SERVER -> com.baba.callvault.integrations.adb.ShizukuProbe(false, NO_SERVER)
            read == ShizukuIdentityProbe.BUSY || read.startsWith(ShizukuIdentityProbe.NO_ANSWER_PREFIX) ->
                com.baba.callvault.integrations.adb.ShizukuProbe(answers = true, identity = read, hung = true)
            else -> com.baba.callvault.integrations.adb.ShizukuProbe(true, read)
        }
    }

    private const val PROBE_TIMEOUT_MS = 1_500L

    /** Whether the user has granted CallVault permission to use Shizuku. */
    fun hasPermission(): Boolean = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Asks Shizuku for permission. The answer arrives on Shizuku's own listener, not from here. */
    fun requestPermission() {
        // A binder call: never on the main thread (BabApps #505), and bounded, one in flight (a hung server pins one worker).
        val ask = Runnable {
            com.baba.callvault.integrations.adb.BoundedCall.run(
                com.baba.callvault.integrations.adb.BoundedName.SHIZUKU_PERMISSION, STOP_PING_CAP_MS,
                log = { SetupLog.w(SetupTag.SHIZUKU_BACKEND, it) },
            ) {
                runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }
                    .onFailure { SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_REQUEST_FAILED, Arg.failure(it))) }
                true
            }
        }
        if (onMainThread()) offMain(ask) else ask.run()
    }

    /**
     * Calls [onResult] each time the user answers a [requestPermission] prompt. Returns the call that
     * unregisters it. Without this a screen only learns the answer the next time something else makes it
     * re-read [hasPermission], so it kept asking for a permission the user had just given.
     */
    fun observePermissionResult(onResult: (granted: Boolean) -> Unit): () -> Unit {
        val listener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PERMISSION_REQUEST_CODE) onResult(grantResult == PackageManager.PERMISSION_GRANTED)
        }
        try {
            Shizuku.addRequestPermissionResultListener(listener)
        } catch (e: RuntimeException) {
            SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_LISTEN_FAILED, Arg.failure(e)))
            return {}
        }
        return { runCatching { Shizuku.removeRequestPermissionResultListener(listener) } }
    }

    /**
     * Asks Shizuku to start the recorder, if it can.
     *
     * Returns [ShizukuStart.Refused] — without side effects — when Shizuku is absent, stopped, or unpermitted. The
     * binder does not arrive by the time this returns; it lands in [RecorderConnection] when Shizuku
     * answers, exactly as the daemon's own delivery does.
     */
    fun start(): ShizukuStart {
        val said = Said()
        val started = synchronized(bindLock) { startLocked(said) }
        said.flush()
        return started
    }

    /**
     * The lines a step says while it holds [bindLock] (BabApps #484 SJ2): built there, written after the lock is released, so no journal
     * write or redaction runs under it. One exception stays inside the lock: [onDelivery]'s "started" line, which has to come before the
     * journal is sealed by the connection that follows it.
     */
    private class Said {
        private val lines = ArrayList<Triple<Char, SafeLine, Throwable?>>()
        fun i(line: SafeLine) { lines += Triple('I', line, null) }
        fun w(line: SafeLine) { lines += Triple('W', line, null) }
        fun d(line: SafeLine) { lines += Triple('D', line, null) }
        fun e(line: SafeLine, t: Throwable? = null) { lines += Triple('E', line, t) }
        fun flush() {
            for ((level, line, t) in lines) {
                val tag = SetupTag.SHIZUKU_BACKEND
                when (level) {
                    'I' -> SetupLog.i(tag, line)
                    'W' -> SetupLog.w(tag, line)
                    'D' -> SetupLog.d(tag, line)
                    else -> SetupLog.e(tag, line, t)
                }
            }
        }
    }

    /**
     * Guards [start]. Without it two callers — the app-start warmup and the first call, say — can both
     * find `connection == null` and both call `bindUserService`, which leaves TWO user services running
     * and the app bound to whichever answered last. Observed on the OP9: two
     * `com.baba.callvault:recorder` processes and "Shizuku started the recorder service" logged twice
     * within milliseconds.
     */
    private val bindLock = Any()

    private fun startLocked(said: Said): ShizukuStart {
        // Bounded (BabApps #505): a hung server leaves this refused instead of pinning the caller, and the stale unbind below only
        // follows a ping that was just answered.
        if (pingServer(com.baba.callvault.integrations.adb.BoundedName.SHIZUKU_START_PING) != Ping.ANSWERED) {
            said.i(SafeLine.of(SetupLines.SB_NOT_RUNNING))
            return ShizukuStart.Refused
        }
        if (!hasPermission()) {
            said.i(SafeLine.of(SetupLines.SB_NO_PERMISSION))
            return ShizukuStart.Refused
        }
        connection?.let { current ->
            val alive = delivered?.let { runCatching { it.isBinderAlive }.getOrDefault(false) }
            if (!ShizukuBinding.isStale(alive, android.os.SystemClock.elapsedRealtime() - boundAtMs)) {
                said.d(SafeLine.of(SetupLines.SB_ALREADY_BOUND))
                // A binding that has delivered nothing yet says when it began, so the caller waits out ITS answer window (N2-016).
                return ShizukuStart.Bound(fresh = false, pendingSinceMs = boundAtMs.takeIf { delivered == null })
            }
            // The recorder this binding delivered is gone (or never came). Remove the record outright so
            // Shizuku starts a fresh process; an "unbind and keep" would hand back the same dead service.
            said.w(SafeLine.of(if (alive == false) SetupLines.SB_STALE_DIED else SetupLines.SB_STALE_NEVER_ANSWERED))
            onShizukuThread {
                runCatching { Shizuku.unbindUserService(userServiceArgs, current, true) }
                    .onFailure { SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_UNBIND_STALE_FAILED, Arg.failure(it))) }
            }
            connection = null
            delivered = null
            RecorderConnection.onBinderDied()
        }

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val faults = DebugFaults.current()
                if (faults.has(DebugFaults.Fault.SHIZUKU_BIND_NEVER_ANSWERS)) {
                    SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_DEBUG_FAULT_DROP))
                    return
                }
                val lateMs = faults.ms(DebugFaults.Fault.SHIZUKU_BIND_LATE)
                if (lateMs > 0 && !lateApplied) {
                    lateApplied = true
                    mainHandler.postDelayed({ onServiceConnected(name, binder) }, lateMs)
                    return
                }
                onDelivery(this, binder)
            }

            /** Set once, so the debug fault delays a delivery only one time. */
            private var lateApplied = false

            override fun onServiceDisconnected(name: ComponentName?) {
                // The same rule as above: a stopped binding's service going away says nothing about
                // the recorder the current binding delivered.
                val said = Said()
                synchronized(bindLock) {
                    if (connection !== this) return
                    said.w(SafeLine.of(SetupLines.SB_DISCONNECTED))
                    RecorderConnection.onBinderDied()
                }
                said.flush()
            }
        }

        // Claimed BEFORE the bind, because the callbacks above compare against it and the answer is
        // delivered on another thread: set afterwards, a fast answer would find itself "not current".
        connection = conn
        delivered = null
        boundAtMs = android.os.SystemClock.elapsedRealtime()
        // A fresh bind supersedes a removal owed from an earlier stop: the server answered the start's ping just now, and the bind
        // replaces the service. Said, never silent (BabApps #505: the debt used to vanish here without a line). The abandoned old
        // connections stay in the list; the next answered stop drops them from Shizuku's set.
        loadOwedOnce()
        if (owed) {
            setOwed(false)
            SetupLog.i(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_OWED_PAID_BY_BIND))
        }
        // On the main thread like every other change to Shizuku's connection list (see [onShizukuThread]). Its result
        // is waited for briefly, so a bind that throws still answers false; a main thread busy in one of the callbacks
        // above (which take bindLock, held here) makes the wait time out instead of deadlocking, and the bind runs
        // right after. The binder itself arrives through the callbacks, which callers already wait for.
        val bound = onShizukuThreadAwaiting(BIND_CALL_WAIT_MS) {
            runCatching { Shizuku.bindUserService(userServiceArgs, conn) }.onFailure {
                synchronized(bindLock) { if (connection === conn) connection = null }
                said.e(SafeLine.of(SetupLines.SB_BIND_FAILED, Arg.failure(it)), it)
            }.isSuccess
        }
        if (bound == false) connection = null
        return if (bound != false) ShizukuStart.Bound(fresh = true) else ShizukuStart.Refused
    }

    /**
     * One delivery on [conn], on the main thread.
     *
     * Shizuku answers a bind on the main thread, later, and a stop() can land in between.
     * Measured on the OP9 on 2026-09-20, after an install-over: app start bound the
     * surviving pre-update service, the post-update recovery removed it 13 ms later, and
     * 4 ms after that THIS callback delivered the removed service's binder. ensureRunning
     * then found "a recorder", asked it to clear the others, and the stale process killed
     * all five fresh ones Shizuku started. The next call recorded nothing.
     *
     * Under bindLock, so a stop() cannot land between the check and the store: it either
     * finishes first and this is ignored, or runs afterwards and sees what was stored — which
     * is what lets RecorderBackend.retireShizukuService find the binder and drop it.
     *
     * W3-G05 §15.1 / §16.3 / MED-4: whether the delivery may serve is worked out at arrival, from the saved mode and the running
     * switch ([ModeSwitchRunner.shizukuDeliveryVerdict]), never from a stored flag. A refusal nulls the binding under bindLock, then
     * unbinds; with `remove` only when the mode the transaction ends in is positively not Shizuku, so Shizuku ends that host (a
     * root host on the OP9, which a shell-uid daemon could not kill). We are on the main thread here, so the removal is the unbind
     * itself; [RecorderBackend.retireShizukuService] (a lock wait and a binder call) cannot run on main.
     */
    private fun onDelivery(conn: ServiceConnection, binder: IBinder?) {
        var refusedWith: DeliveryVerdict? = null
        val said = Said()
        val accepted = synchronized(bindLock) {
            if (connection !== conn) {
                said.i(SafeLine.of(SetupLines.SB_IGNORED_STOPPED))
                return@synchronized false
            }
            val verdict = ModeSwitchRunner.shizukuDeliveryVerdict(savedModeIsShizuku())
            if (verdict != DeliveryVerdict.ACCEPT) {
                connection = null
                delivered = null
                refusedWith = verdict
                return@synchronized false
            }
            if (binder == null || !binder.pingBinder()) {
                said.e(SafeLine.of(SetupLines.SB_DEAD_BINDER))
                return@synchronized false
            }
            SetupLog.i(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_STARTED))
            delivered = binder
            RecorderConnection.onBinderReceived(IRecorderService.Stub.asInterface(binder))
            // W3-G05 §14.3: the host that answered is the version this build asked for; the next bind of another build compares to it.
            appContext?.let { ShizukuHostVersion.record(it) }
            true
        }
        said.flush()
        refusedWith?.let { verdict ->
            val remove = verdict == DeliveryVerdict.REFUSE_REMOVE
            runCatching { Shizuku.unbindUserService(userServiceArgs, conn, remove) }
                .onFailure { SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_UNBIND_REFUSED_FAILED, Arg.failure(it))) }
            appContext?.let { SwitchLog.line(it, SafeLine.of(SwitchLines.SW_SHIZUKU_DELIVERY_REFUSED, Arg.code(verdict), Arg.line(ModeSwitchRunner.describeForDeliveryLine()))) }
        }
        if (!accepted || binder == null) return
        // Same death handling the daemon path gets: the holder must clear itself, or callers
        // meet a DeadObjectException instead of an honest "not connected".
        runCatching { binder.linkToDeath(RecorderConnection.deathRecipient, 0) }
            .onFailure { SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_LINK_FAILED, Arg.failure(it))) }
    }

    /**
     * Forgets the binding when Shizuku's server dies. A user service does not survive its Shizuku server, but
     * [connection] did — so when Shizuku came back, [startLocked] answered "Already bound" to a server that no
     * longer had the service and never bound again. Measured on the OP9 on 2026-09-14: Shizuku restarted, the
     * warning cleared, and the recorder never returned until the app process died.
     */
    fun onShizukuDied() {
        var died = false
        synchronized(bindLock) { died = dropStaleBinding() }
        ShizukuStatusRead.invalidate() // a reading from before the death is not evidence about now
        if (died) SetupLog.i(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_DIED))
    }

    /** Under [bindLock]: forgets the binding; true when there was one (its line is written after the lock). */
    private fun dropStaleBinding(): Boolean {
        // Only a binding of ours is stale. With none, the recorder CallVault is talking to — in built-in mode, the
        // ADB daemon — has nothing to do with Shizuku and must not be dropped because Shizuku's server went away.
        if (connection == null) return false
        connection = null
        delivered = null
        RecorderConnection.onBinderDied()
        return true
    }

    /**
     * Stops the Shizuku-hosted recorder.
     *
     * [remove] `true` tells Shizuku to forget the daemon service entirely rather than leave it running
     * for the next bind — which is what switching back to standalone mode means, and what must happen
     * before the ADB path starts a second recorder that would fight this one for the audio input.
     */
    /** BabApps #505: a removal that could not be asked of an unanswering server, paid by the next [stop] that finds it answering. */
    @Volatile private var owed = false

    /** The connection a skipped unbind left in Shizuku's local set; passed when the owed removal is paid so the set drops it. */
    private val abandoned = mutableListOf<ServiceConnection>()

    internal fun removalOwed(): Boolean = owed

    /** What the saved file said, or null while it is unknown (not read yet, unreadable, or never written by this process). */
    @Volatile private var savedOwed: Boolean? = null
    @Volatile private var owedLoaded = false

    /**
     * Reads the debt an earlier app process saved, once, under [bindLock] (BabApps #519 item 2). [attach], [stop] and the bind all come
     * here first, so no bind or stop can precede it, whatever order the callers run in. A debt found is said; a file that cannot be read
     * is said too (the debt is then taken as not owed). A debt set before the context was known is saved now.
     */
    internal fun loadOwedOnce() {
        if (owedLoaded) return
        val context = appContext ?: return
        val saved = ShizukuOwedStore.read(context) // the disk read stays out of the lock when this is the outermost caller
        var say: SafeLine? = null
        synchronized(bindLock) {
            if (owedLoaded) return
            owedLoaded = true
            if (saved == null) {
                say = SafeLine.of(ShizukuLines.SB_OWED_UNREADABLE)
            } else {
                savedOwed = saved
                if (saved && !owed) {
                    owed = true
                    say = SafeLine.of(ShizukuLines.SB_OWED_RESTORED)
                }
            }
            persistOwed(sayNoContext = false)
        }
        say?.let { if (saved == null) SetupLog.w(SetupTag.SHIZUKU_BACKEND, it) else SetupLog.i(SetupTag.SHIZUKU_BACKEND, it) }
    }

    /** Every change of the debt goes through here: memory first, then the file when it does not already say the same. */
    private fun setOwed(value: Boolean) {
        val changed = owed != value
        owed = value
        persistOwed(sayNoContext = changed)
    }

    private fun persistOwed(sayNoContext: Boolean) {
        val context = appContext
        if (context == null) {
            if (sayNoContext) SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(ShizukuLines.SB_OWED_NOT_SAVED_NO_CONTEXT))
            return
        }
        if (savedOwed == owed) return
        if (ShizukuOwedStore.save(context, owed, commit = !onMainThread())) savedOwed = owed
        else SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(ShizukuLines.SB_OWED_NOT_SAVED))
    }

    internal fun resetOwedRemovalForTest() {
        owed = false
        appContext?.let { ShizukuOwedStore.save(it, false, commit = true) }
        owedLoaded = false
        savedOwed = null
        abandoned.clear()
    }

    /** What a new app process starts with: the debt is gone from memory, the saved file stays, nothing is loaded yet. */
    internal fun forgetMemoryOfOwedRemovalForTest() { owed = false; owedLoaded = false; savedOwed = null; abandoned.clear() }

    /** Runs [block] holding the bind lock, as a cold start's bind does (a test of what must never wait for it). */
    internal fun underBindLockForTest(block: () -> Unit) = synchronized(bindLock) { block() }

    internal fun detachContextForTest() { appContext = null; owedLoaded = false; savedOwed = null }

    /** Test seam: where a main-thread caller's stop/permission work runs. Production: the shared IO executor. */
    @Volatile internal var offMain: (Runnable) -> Unit = { r -> kotlinx.coroutines.Dispatchers.IO.asExecutor().execute(r) }

    private fun onMainThread() = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

    /** How long a stop waits for the server to answer a ping before it gives up and owes the removal. */
    private const val STOP_PING_CAP_MS = 1_000L

    /** An unbind on the main thread slower than this is said (the known gap: the server can hang after the ping). */
    private const val SLOW_UNBIND_MS = 1_000L

    /** What a bounded ping said: answered, dead (no server: not installed or not running, nothing to remove), or UNKNOWN (hung, busy, threw). */
    internal enum class Ping { ANSWERED, DEAD, UNKNOWN }

    /** [slot] is the caller's own: a stop's hung ping must never make a start Busy (BabApps #505 r3). */
    private fun pingServer(slot: com.baba.callvault.integrations.adb.BoundedName = com.baba.callvault.integrations.adb.BoundedName.SHIZUKU_PING): Ping = when (
        val r = com.baba.callvault.integrations.adb.BoundedCall.run(
            slot, STOP_PING_CAP_MS,
            log = { SetupLog.w(SetupTag.SHIZUKU_BACKEND, it) },
        ) { Shizuku.pingBinder() }
    ) {
        is com.baba.callvault.integrations.adb.BoundedResult.Done -> if (r.value) Ping.ANSWERED else Ping.DEAD
        else -> Ping.UNKNOWN
    }

    /**
     * The unbind is a binder call and runs on the main thread (see [onShizukuThread]), so it is only queued once a bounded ping on a
     * worker has said the server answers (BabApps #505: a hung server blocked main here, then ForegroundServiceDidNotStartInTime).
     * Three outcomes: ANSWERED asks the server; DEAD (no server, the normal standalone phone) has nothing to remove and owes nothing;
     * UNKNOWN (hung or busy) drops the local binding and owes the removal. A caller on the main thread is moved to a worker: the
     * ping can take a second and main must not wait for it.
     */
    fun stop(remove: Boolean = true) {
        // The local binding goes first and at once, on any thread: a late answer on it is then ignored (the stale-callback rule).
        val conn = synchronized(bindLock) {
            val current = connection
            connection = null
            delivered = null
            RecorderConnection.onBinderDied()
            current
        }
        // The ping can take a second: a caller on the main thread does not wait for it.
        if (onMainThread()) offMain(Runnable { finishStop(remove, conn) }) else finishStop(remove, conn)
    }

    private fun finishStop(remove: Boolean, conn: ServiceConnection?) {
        val ping = pingServer()
        synchronized(bindLock) {
            // A newer binding began meanwhile: its service is the same one (matched by args), and removing it would kill the new start.
            if (connection != null) return
            loadOwedOnce() // here, on the worker, under the lock the stop takes anyway
            when (ping) {
                Ping.ANSWERED -> {
                    val paying = owed
                    val old = abandoned.toList()
                    setOwed(false)
                    abandoned.clear()
                    if (paying) SetupLog.i(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_OWED_PAID))
                    unbindOnMain(conn ?: NO_OP_CONNECTION, remove = remove || paying, alsoRemoveOld = old)
                }
                Ping.DEAD -> {
                    if (owed) SetupLog.i(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_OWED_DROPPED_DEAD))
                    setOwed(false)
                    abandoned.clear()
                }
                Ping.UNKNOWN -> if (remove) {
                    setOwed(true)
                    if (conn != null && abandoned.none { it === conn }) abandoned.add(conn)
                    SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_STOP_SERVER_SILENT))
                }
            }
        }
    }

    // NOT `connection ?: return` before the unbind. A daemon(true) user service outlives the app process, so after any
    // restart this process has no connection to a service that is still very much running, and returning early there left it
    // alive while the ADB daemon started alongside it (OP9: two recorder processes AND our own daemon). Shizuku matches user
    // services by their args, not by the connection object, so a throwaway connection is enough to remove one never bound.
    private fun unbindOnMain(conn: ServiceConnection, remove: Boolean, alsoRemoveOld: List<ServiceConnection>) {
        run {
            onShizukuThread {
                val startedAt = android.os.SystemClock.elapsedRealtime()
                runCatching { Shizuku.unbindUserService(userServiceArgs, conn, remove) }
                    .onFailure { SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_UNBIND_FAILED, Arg.failure(it))) }
                // The owed removal also takes its abandoned connection out of Shizuku's local set (it would otherwise keep it for good).
                alsoRemoveOld.filter { it !== conn }.forEach { old ->
                    runCatching { Shizuku.unbindUserService(userServiceArgs, old, remove) }
                        .onFailure { SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_UNBIND_FAILED, Arg.failure(it))) }
                }
                val tookMs = android.os.SystemClock.elapsedRealtime() - startedAt
                if (tookMs > SLOW_UNBIND_MS) SetupLog.w(SetupTag.SHIZUKU_BACKEND, SafeLine.of(SetupLines.SB_UNBIND_SLOW, Arg.ms(tookMs)))
            }
        }
    }
}

private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

/**
 * Runs a call that changes Shizuku's list of connections on the main thread, queued and not waited for.
 *
 * Shizuku 13.1.5 keeps that list in a plain HashSet and walks it on the main thread when a recorder dies
 * (`ShizukuServiceConnection.died`). Binding and unbinding add to and remove from the same set, and we did that from
 * background threads: retiring the recorder (destroy, then unbind) crashed the app with a
 * ConcurrentModificationException in `died` (OP9, 2026-11-07, the stuck-microphone heal; the post-update retire takes
 * the same path). On the main thread every change and every walk of the set happen one after another, in the order
 * they were asked for. Not waited for: our callers hold `bindLock`, and the main thread's callbacks take it, so
 * waiting could deadlock.
 */
private fun onShizukuThread(block: () -> Unit) {
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block() else mainHandler.post(block)
}

/** How long a bind waits for its main-thread call to report back. */
private const val BIND_CALL_WAIT_MS = 2_000L

/** Like [onShizukuThread], but waits up to [waitMs] for the answer; null when it did not come in time. */
private fun onShizukuThreadAwaiting(waitMs: Long, block: () -> Boolean): Boolean? {
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
    val result = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
    val done = java.util.concurrent.CountDownLatch(1)
    mainHandler.post {
        try {
            result.set(block())
        } finally {
            done.countDown()
        }
    }
    return if (done.await(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS)) result.get() else null
}

/**
 * Stands in for a connection this process never made, so a service left running by a previous process
 * can still be removed. Its callbacks are never expected to fire.
 */
private val NO_OP_CONNECTION = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
    override fun onServiceDisconnected(name: ComponentName?) = Unit
}

/** Indirection so the args above do not drag a BuildConfig import through every file that reads them. */
private object BuildConfigPackage {
    val name: String get() = com.baba.callvault.BuildConfig.APPLICATION_ID
}

/**
 * One bounded read of the Shizuku server's identity. A binder call stuck in `getUid()` cannot be interrupted, so while
 * one is in flight no second is submitted ("identity read still busy"): threads cannot pile up behind it.
 */
internal class ShizukuIdentityProbe(private val timeoutMs: Long, private val readIdentity: () -> String) {
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "cv-shizuku-probe").apply { isDaemon = true }
    }

    private val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    companion object {
        const val BUSY = "identity read still busy"
        const val NO_ANSWER_PREFIX = "identity unreadable: no answer within"
    }

    fun read(): String {
        if (!inFlight.compareAndSet(false, true)) return BUSY
        val task = executor.submit<String> { try { readIdentity() } finally { inFlight.set(false) } }
        return try {
            task.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            task.cancel(true)
            "$NO_ANSWER_PREFIX ${timeoutMs}ms"
        } catch (e: Exception) {
            "identity unreadable: ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}: ${e.cause?.message ?: e.message}"
        }
    }
}
