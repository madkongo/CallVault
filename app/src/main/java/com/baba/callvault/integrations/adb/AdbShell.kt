/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.FailureText
import com.baba.callvault.utils.safelog.templates.AdbLines
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import com.baba.callvault.services.recording.KeepAliveJoinWords
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import android.content.Context
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.FailureChain
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.ListSep
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream

/** Thin facade over the embedded ADB connection for the recording pipeline. */
object AdbShell {
    private const val TAG = "CV:AdbShell"

    /**
     * Serializes ADB operations that hold the connection for a while or tear it down/rebuild it —
     * the recorder-daemon launch (which toggles Wireless debugging and reconnects) and the update
     * installer (which streams the whole APK over one exec: stream). Run concurrently they corrupt
     * each other: the daemon launcher's reconnect closes the installer's in-flight stream ("Stream
     * closed mid-send"). Both take this lock so one waits for the other instead of colliding.
     *
     * A [HeavyAdbLock] (G06-A): only the launcher waits in stop-aware slices; every other site blocks as the old monitor
     * did. Never `synchronized` on it (HeavyLockMonitorGuardTest).
     */
    val heavyAdbLock = HeavyAdbLock()
    /** Reduced from 25 s so the recording path fails fast instead of hanging while falsely appearing to record. */
    private const val MDNS_TIMEOUT_MS = 12_000L
    /**
     * Small settle after toggling Wireless debugging on, before we begin mDNS discovery. Kept short
     * (was 4 s) because [AdbMdns.discoverPort] is event-driven and already blocks until adbd actually
     * advertises — so a long fixed pre-sleep was mostly dead time on the post-boot cold-start path.
     */
    private const val WD_START_WAIT_MS = 750L

    /** How long Wireless debugging stays off in a restart cycle, so AdbService sees a real change. */
    private const val WD_CYCLE_OFF_MS = 1_500L

    /** How long a debugging-switch change gets to finish before adbd is started again. */
    private const val REVIVE_SETTLE_MS = 2_000L

    /** How long to wait for adbd to report running after a revival. */
    private const val ADBD_REVIVE_WAIT_MS = 5_000L
    /** Time to let adbd restart into tcp mode after opening the `tcpip:` service, before reconnecting. */
    private const val TCPIP_RESTART_WAIT_MS = 1500L
    /** Settle after dropping the (now-dead) pre-restart connection, before the loopback reconnect. */
    private const val POST_DISCONNECT_WAIT_MS = 500L
    /** Hard cap on the tcpip: arm open (adbd restarts mid-open, so the call can stall — don't wait forever). */
    private const val ARM_FIRE_CAP_MS = 3000L

    /** The pairing refresh's connect over Wireless debugging (design E2 step 1). */
    private const val PAIRING_CONNECT_BUDGET_MS = 3_000L
    /** One loopback try inside the pairing refresh: a listener that is there answers at once, a stalled handshake is the next slice's job (round 2 M2). */
    internal const val PAIRING_LOOPBACK_BUDGET_MS = 1_000L
    /** Max time to wait for an armed-but-restarting loopback listener to reappear before re-arming via WD. */
    private const val LOOPBACK_SELFHEAL_MS = 12_000L
    /**
     * How long after a `tcpip:` arm an unset `service.adb.tcp.port` still means "adbd is restarting"
     * rather than "the arm never landed". Measured on the OP12's 17:28 boot: two seconds in, the property
     * was still unset on an arm that had in fact landed. Generous because the cost of being wrong in this
     * direction is a wasted round, another adbd restart, and another borrowed Wireless-debugging cycle.
     */
    private const val LOOPBACK_ARM_GRACE_MS = 5_000L
    /** Poll interval while waiting for the loopback listener to self-heal after an adbd restart. */
    private const val LOOPBACK_RETRY_INTERVAL_MS = 1500L
    /** Sentinel echoed by [waitForShellReady] to confirm adbd actually answers a shell command. */
    private const val SHELL_PROBE_TOKEN = "cv_shell_ok"
    /** Poll interval between shell-readiness probes while adbd is coming back after a restart. */
    private const val SHELL_PROBE_INTERVAL_MS = 400L
    /** How long a rescue waits to drop the ADB connection before leaving it to finish on its own. */
    private const val DROP_BUDGET_MS = 3_000L
    /** Hard cap per shell probe so a half-open (mid-restart) adbd connection can never hang the caller. */
    private const val SHELL_PROBE_CAP_MS = 1500L

    /**
     * Hard cap on one ADB connect INCLUDING its CNXN/AUTH handshake. The library's connect has no
     * timeout of its own, so without this a handshake interrupted by an adbd restart parks the caller
     * forever while it holds [connectLock] and (usually) [heavyAdbLock]. Generous enough
     * for a healthy local handshake, which is milliseconds over loopback.
     */
    private const val CONNECT_BUDGET_MS = 8_000L

    private const val LOOPBACK_HOST = "127.0.0.1"

    /**
     * The already-open-port probe's look at one port: the same values ConnectPortFinder's loopback search uses
     * (a loopback connect is accepted or refused at once; these only bound a wedged stack).
     */
    private const val OPEN_PORT_CONNECT_TIMEOUT_MS = 150
    private const val OPEN_PORT_READ_TIMEOUT_MS = 500

    /** Probing for already-open ports stops after this; at most one real connect follows. See [OpenAdbPortScan]. */
    private const val OPEN_PORT_PROBE_BUDGET_MS = 2_000L

    /** Remembers an already-open-port miss so it is not asked again on every connect. See [connectAlreadyOpenPort]. */
    private val openPortGate = OpenAdbPortGate()

    /**
     * How long a caller waits to ENTER [ensureConnected] / [forceReconnect] / the Wireless-debugging connect
     * while another thread is inside, before giving up with "not connected".
     *
     * Every step inside is bounded, so a healthy holder leaves within its longest bounded run. 📐 CALCULATED
     * from the constants, not measured:
     * - Wireless debugging: WD settle 0.75 s + last-good probe 0.6 s + mDNS 12 s + loopback search 5 s +
     *   handshake 8 s ≈ 26.4 s on failure; ≈ 29 s with the 2.5 s settle on success.
     * - Offline (loopback): two candidate ports × 8 s + the 12 s self-heal window + one more round that
     *   starts just inside it (1.5 s pause + 2 × 8 s) + 2.5 s settle ≈ 48 s, the worst being adbd accepting
     *   TCP and never answering the handshake on every attempt.
     *
     * 60 s sits above both, so a second caller behind a slow-but-healthy holder still waits and then finds
     * the connection, exactly as it did with `@Synchronized`. Only a holder parked somewhere nobody bounded
     * (libadb's own lock, a shell read with no EOF) makes it give up — where before it waited forever.
     */
    private const val CONNECT_ENTRY_WAIT_MS = 60_000L

    /**
     * Serialises the connect paths, replacing the old `@Synchronized` object monitor (see [BoundedEntryLock]).
     * Re-entrant like the monitor; lock order is unchanged: [heavyAdbLock] first, then this.
     */
    // W3-G06 §2.6 (M3): a call start waiting to enter leaves at its STOP within one slice; other callers wait as before.
    private val connectLock = BoundedEntryLock(CONNECT_ENTRY_WAIT_MS) { com.baba.callvault.server.BringUpDeadline.current()() }

    /** General L3 (G06-B2): the call's STOP ended the wait for the connect lock; not a busy lock. */
    private fun logConnectStopped(what: ConnectEntry) {
        SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CONNECT_STOPPED, what.arg()))
    }

    private fun logConnectBusy(what: ConnectEntry, holder: String?) {
        SetupLog.w(
            SetupTag.ADB_SHELL,
            if (holder == null) SafeLine.of(SetupLines.CONNECT_BUSY_GONE, what.arg(), Arg.ms(CONNECT_ENTRY_WAIT_MS))
            else SafeLine.of(SetupLines.CONNECT_BUSY, what.arg(), Arg.ms(CONNECT_ENTRY_WAIT_MS), Arg.threadName(holder)),
        )
    }

    /** Who is entering the connect lock, as the two lines above name it: a closed set, never a caller's text. */
    private enum class ConnectEntry(private val word: SetupLines) {
        ENSURE_CONNECTED(SetupLines.CONNECT_WHAT_ENSURE),
        WD_CONNECT(SetupLines.CONNECT_WHAT_WD),
        FORCE_RECONNECT(SetupLines.CONNECT_WHAT_FORCE),
        ;

        fun arg(): Arg = Arg.line(SafeLine.of(word))
    }

    /**
     * Ensures the ADB connection is up (mDNS-discover the connect port, connect, settle).
     * Call off main thread. On success, persists the "ADB paired" flag so the onboarding gate
     * is not shown again on subsequent launches (a live connection only exists per-process).
     *
     * If Wireless debugging is off (e.g. after an OEM reboot) and the app holds
     * WRITE_SECURE_SETTINGS, it re-enables Wireless debugging before starting mDNS discovery.
     *
     * **Serialised** (was `@Synchronized`, now [connectLock]): when a call wakes the app, the launch
     * auto-connect (CallVaultApplication) and the recording path both call this at once. Without
     * serialization they raced — one connected while the other checked `isConnected` a moment too early,
     * tried its own connect, lost, and reported "not connected". Serializing makes the second caller wait,
     * then see the live connection and return true. The wait is bounded by [CONNECT_ENTRY_WAIT_MS]: behind
     * a holder that never comes back, this returns false rather than parking forever.
     *
     * @return true if already connected or newly connected successfully; false on failure.
     */
    fun ensureConnected(context: Context): Boolean =
        connectLock.withLockOrElse(onBusy = { logConnectBusy(ConnectEntry.ENSURE_CONNECTED, it); false }, onStopped = { logConnectStopped(ConnectEntry.ENSURE_CONNECTED); false }) {
            ensureConnectedLocked(context)
        }

    private fun ensureConnectedLocked(context: Context): Boolean {
        val mgr = AdbConnectionManager.getInstance(context)
        if (mgr.isConnected) {
            PairingLoss.recordConnected(context)
            AppPreferences(context).setAdbPaired(true)
            grantSecureSettingsIfNeeded(context)
            return true
        }
        // OFFLINE MODE = LOOPBACK ONLY. We deliberately do NOT enable Wireless Debugging on this hot path:
        // writing adb_wifi_enabled restarts adbd, and when classic-tcpip (loopback) is the daemon's only
        // lifeline that restart KILLS the daemon. On-device heartbeat proof: the WD-enable churn was the
        // PRIMARY cause of every daemon death — with WD kept off and loopback armed the daemon persists
        // across screen-off + deep doze (~30 min, Athena-limited). If loopback is DOWN (e.g. tcpip cleared
        // on reboot) we do NOT fall back to persistent WD here; the launcher re-arms loopback via
        // [armLoopbackIfNeeded] (a deliberate, transient one-time WD bootstrap), which is not this churn.
        if (AppPreferences(context).isOfflineRecordingEnabled()) {
            var ok = connectLoopback(context)
            // Loopback can be MOMENTARILY unavailable while adbd restarts (a USB plug/unplug transition,
            // or a WD toggle) — but the tcpip listener SELF-HEALS because `service.adb.tcp.port` persists
            // across adbd restarts, so it reappears within a few seconds. If the port is still armed, WAIT
            // for it rather than re-arm via WD (which is what caused the transient WD "blips" on unplug).
            // Only when the port is genuinely gone (e.g. tcpip cleared on reboot) do we let the caller
            // re-arm — distinguished by isLoopbackArmed() so a post-reboot connect isn't delayed here.
            //
            // The window is measured on the clock, not by adding up the sleeps: each connect inside it can take
            // up to CONNECT_BUDGET_MS per port when adbd accepts TCP and never answers the handshake, and
            // counting only the sleeps let eight such rounds run ~140 s past a "12 s" window. When connects are
            // refused at once (the normal case) the two are the same.
            if (!ok && isLoopbackArmed(context)) {
                val startedAt = SystemClock.elapsedRealtime()
                val deadline = startedAt + LOOPBACK_SELFHEAL_MS
                var gaveUp = false
                while (!ok && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(LOOPBACK_RETRY_INTERVAL_MS)
                    ok = connectLoopback(context)
                    // service.adb.tcp.port persists while adbd is stopped, so "armed" proves nothing, and nobody
                    // restarts it. A stopped reading alone is normal mid-restart (a USB change); only one that
                    // persists ends the wait, and the revival decision comes next (GH89-4, C65, M1).
                    if (!ok && adbdPersistentlyStopped()) {
                        SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.LOOPBACK_GAVE_UP, Arg.ms(StoppedAdbdWaits.GIVE_UP_AFTER_MS), Arg.ms(LOOPBACK_SELFHEAL_MS)))
                        gaveUp = true
                        break
                    }
                }
                val waited = SystemClock.elapsedRealtime() - startedAt
                if (ok) SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.LOOPBACK_SELF_HEALED, Arg.ms(waited)))
                else if (!gaveUp) SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.LOOPBACK_NOT_BACK, Arg.ms(waited)))
            }
            // Last, a tcp listener the ROM itself opened (persist.adb.tcp.port, listen_addrs, 5555), leaving out
            // the ports connectLoopback was just refused on. Free when there is none: see [connectAlreadyOpenPort].
            if (!ok) {
                val tried = LoopbackPorts.candidates(AppPreferences(context).getLoopbackAdbPort(), adbdTcpPort()).toSet()
                ok = connectAlreadyOpenPort(context, alreadyTried = tried)
            }
            if (ok) onConnected(context)
            return ok
        }
        if (connectViaWirelessDebugging(context)) return true
        // Only once Wireless debugging could not give us a connection, so a phone where it works behaves
        // exactly as before. This is the case that matters: no Wi-Fi, on a ROM whose adbd listens on tcp anyway.
        if (!connectAlreadyOpenPort(context, alreadyTried = emptySet())) return false
        onConnected(context)
        return true
    }

    /** The pause after a new connection: [ConnectSettle.DEFAULT_MS], or a debug fault's value (D1). Said when it is not the default. */
    private fun settleMs(): Long {
        val ms = ConnectSettle.ms(com.baba.callvault.server.DebugFaults.current())
        if (ms != ConnectSettle.DEFAULT_MS) {
            SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CONNECT_SETTLE_DEBUG, Arg.ms(ms), Arg.ms(ConnectSettle.DEFAULT_MS)))
        }
        return ms
    }

    /** What every new connection does before it is handed out: settle, and record that the key is accepted. */
    private fun onConnected(context: Context) {
        Thread.sleep(settleMs())
        PairingLoss.recordConnected(context)
        AppPreferences(context).setAdbPaired(true)
        grantSecureSettingsIfNeeded(context)
    }

    /**
     * Connects over a tcp port adbd was **already** listening on without anyone arming it — the ROM's own
     * `persist.adb.tcp.port` / `service.adb.listen_addrs`, or a live `service.adb.tcp.port` CallVault did not arm —
     * so no Wi-Fi and no Wireless debugging are
     * needed. See [LoopbackPorts.alreadyOpenCandidates] for how this differs from the offline-mode listener.
     *
     * Never slows the normal path:
     * - each port is first asked with one plain `CNXN` ([AdbWireProbe], bounded by [OPEN_PORT_CONNECT_TIMEOUT_MS] +
     *   [OPEN_PORT_READ_TIMEOUT_MS]); on phones where no property names a port, nothing is dialled at all;
     * - only the FIRST port that answers as classic adbd gets a real (bounded, [CONNECT_BUDGET_MS]) connect, and
     *   probing stops after [OPEN_PORT_PROBE_BUDGET_MS] — so the whole call is ≤ 2 + 0.65 + 8 ≈ 10.7 s 📐, which
     *   keeps offline mode's worst case (≈ 48 s before this) inside the 60 s [CONNECT_ENTRY_WAIT_MS];
     * - a miss (nothing answered as adb) is remembered in memory ([OpenAdbPortGate]) for 10 min or until adbd's
     *   tcp ports change, so it is not asked on every connect.
     *
     * The connect authenticates with CallVault's key. If adbd did not know that key it would show Android's
     * "Allow debugging?" prompt, so nothing is probed at all until CallVault has connected once with it
     * ([AppPreferences.isAdbPaired]) — the pairing that authorised the key for Wireless debugging authorises it
     * for adbd's tcp listener too.
     */
    private fun connectAlreadyOpenPort(context: Context, alreadyTried: Set<Int>): Boolean {
        if (!AppPreferences(context).isAdbPaired()) return false
        val candidates = LoopbackPorts.alreadyOpenCandidates(
            serviceTcpPort = adbdTcpPort(),
            persistTcpPort = LoopbackPorts.parse(getSystemProperty("persist.adb.tcp.port")),
            listenAddrPorts = LoopbackPorts.parseListenAddrs(getSystemProperty("service.adb.listen_addrs")),
            alreadyTried = alreadyTried,
            ourPort = AppPreferences(context).getLoopbackAdbPort(),
        )
        val ports = openPortGate.portsToProbe(candidates, SystemClock.elapsedRealtime())
        if (ports.isEmpty()) return false
        val mgr = AdbConnectionManager.getInstance(context)
        val outcome = OpenAdbPortScan.run(
            ports,
            probeBudgetMs = OPEN_PORT_PROBE_BUDGET_MS,
            now = { SystemClock.elapsedRealtime() },
            isConnected = { mgr.isConnected },
            probe = { AdbWireProbe.probe(LOOPBACK_HOST, it, OPEN_PORT_CONNECT_TIMEOUT_MS, OPEN_PORT_READ_TIMEOUT_MS) },
            connect = { port ->
                connectBounded(context, SafeLine.of(AdbLines.CN_WHAT_OPEN, Arg.port(port))) { mgr.connect(LOOPBACK_HOST, port) }.also { ok ->
                    if (ok) SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.OPEN_PORT_CONNECTED, Arg.port(port)))
                    else SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.OPEN_PORT_NOT_COMPLETED, Arg.port(port)))
                }
            },
        )
        when (outcome) {
            OpenAdbPortScan.Outcome.CONNECTED -> openPortGate.recordHit()
            OpenAdbPortScan.Outcome.ALREADY_CONNECTED -> Unit
            OpenAdbPortScan.Outcome.BUDGET_SPENT ->
                SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.OPEN_PORT_BUDGET, Arg.ms(OPEN_PORT_PROBE_BUDGET_MS), Arg.list(ports.map { Arg.port(it) }, ListSep.COMMA)))
            // Not cached: an adb answer with a failed connect is usually adbd mid-restart; the next connect asks again.
            OpenAdbPortScan.Outcome.ADB_ANSWERED_NOT_CONNECTED -> Unit
            OpenAdbPortScan.Outcome.NOTHING_ANSWERED -> {
                openPortGate.recordMiss(candidates, SystemClock.elapsedRealtime())
                SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.OPEN_PORT_NONE, Arg.list(ports.map { Arg.port(it) }, ListSep.COMMA)))
            }
        }
        return outcome == OpenAdbPortScan.Outcome.CONNECTED || outcome == OpenAdbPortScan.Outcome.ALREADY_CONNECTED
    }

    /**
     * What to do with Wireless debugging now that the daemon is up — see [WirelessDebuggingPolicy].
     *
     * Reads the two things that keep `adbd` alive independently of Wireless debugging: USB debugging,
     * and our own loopback listener.
     */
    fun wirelessDebuggingPlan(context: Context): WirelessDebuggingPlan = WirelessDebuggingPolicy.plan(
        isUsbDebuggingEnabled = isUsbDebuggingEnabled(context),
        isLoopbackArmed = isLoopbackArmed(context),
    )

    /**
     * Whether USB debugging is enabled. It keeps `adbd` running whether or not a cable is attached, so
     * it counts as a transport for the purposes of [wirelessDebuggingPlan].
     */
    fun isUsbDebuggingEnabled(context: Context): Boolean = usbDebuggingState(context).isOn

    /**
     * USB debugging as three states, because Android 17 made the setting lie.
     *
     * `Settings.Global.ADB_ENABLED` reads `0` for every app on a redacting build whatever the truth, so
     * the raw read is corroborated against `init.svc.adbd` — see [UsbDebuggingPolicy] for the two measured
     * rules that make that sound, and for why the Android version cannot be used to decide it.
     *
     * Prefer this over [isUsbDebuggingEnabled] anywhere the answer is shown to the user or used to
     * explain a failure: `isOn` is "proven on", and only `isOff` may be called off.
     */
    fun usbDebuggingState(context: Context): UsbDebuggingState = UsbDebuggingPolicy.of(
        settingSaysOn = usbDebuggingSettingSaysOn(context),
        adbd = adbdState(),
        wirelessDebuggingOn = WirelessDebuggingReading.isOnWithoutBlocking(context),
        shellSaysOn = UsbDebuggingShellRead.current(),
    )

    /** What decides [usbDebuggingState] now, and so whether to ask the recorder. See [UsbDebuggingPolicy.shellReadNeed]. */
    fun usbDebuggingShellReadNeed(context: Context): ShellReadNeed = UsbDebuggingPolicy.shellReadNeed(
        settingSaysOn = usbDebuggingSettingSaysOn(context),
        adbd = adbdState(),
        wirelessDebuggingOn = WirelessDebuggingReading.isOnWithoutBlocking(context),
    )

    /** The app's own `adb_enabled` read. A 1 is the truth; a 0 may be Android 17's redaction. */
    private fun usbDebuggingSettingSaysOn(context: Context): Boolean = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, "adb_enabled", 0) == 1
    }.getOrDefault(false)

    /**
     * True if adbd has a classic-tcpip listener we can use on loopback: ours, or, in offline mode, one another
     * app armed (a Shizuku fork's TCP mode). See [LoopbackPorts.isUsable]. `service.adb.tcp.port` PERSISTS
     * across adbd restarts (only a reboot clears it), so "armed but connect refused" means adbd is mid-restart
     * and the port will come back — worth waiting for instead of re-arming via Wireless Debugging.
     */
    internal fun isLoopbackArmed(context: Context): Boolean {
        val prefs = AppPreferences(context)
        return LoopbackPorts.isUsable(prefs.getLoopbackAdbPort(), adbdTcpPort(), prefs.isOfflineRecordingEnabled())
    }

    /**
     * Whether adbd has a tcp listener the ROM itself opened that answers as classic adbd on loopback right now — the
     * same ports and the same probe [connectAlreadyOpenPort] uses, so "reachable" here means the connect path can
     * take it. Needs no network (127.0.0.1). Read-only: it only asks each candidate port one plain `CNXN`, bounded
     * by [OPEN_PORT_CONNECT_TIMEOUT_MS] + [OPEN_PORT_READ_TIMEOUT_MS] per port, and never connects. False until
     * CallVault has connected once with its key ([AppPreferences.isAdbPaired]), as in [connectAlreadyOpenPort].
     */
    internal fun isAdbdTcpPortReachable(context: Context): Boolean {
        val prefs = AppPreferences(context)
        if (!prefs.isAdbPaired()) return false
        val ports = LoopbackPorts.alreadyOpenCandidates(
            serviceTcpPort = adbdTcpPort(),
            persistTcpPort = LoopbackPorts.parse(getSystemProperty("persist.adb.tcp.port")),
            listenAddrPorts = LoopbackPorts.parseListenAddrs(getSystemProperty("service.adb.listen_addrs")),
            alreadyTried = emptySet(),
            ourPort = prefs.getLoopbackAdbPort(),
        )
        return ports.any {
            LoopbackPorts.isAlreadyOpenAdb(AdbWireProbe.probe(LOOPBACK_HOST, it, OPEN_PORT_CONNECT_TIMEOUT_MS, OPEN_PORT_READ_TIMEOUT_MS))
        }
    }

    /** True only when the listener is the one CallVault armed, so it is ours to close. */
    private fun isOwnLoopbackArmed(context: Context): Boolean =
        LoopbackPorts.isOurs(AppPreferences(context).getLoopbackAdbPort(), adbdTcpPort())

    /** True when the listener CallVault armed is open right now (UI-2: it is what a "left open" message is about). */
    internal fun isOwnLoopbackListenerOpen(context: Context): Boolean =
        runCatching { LoopbackPorts.isListening(adbdTcpPort()) && isOwnLoopbackArmed(context) }.getOrDefault(false)

    internal fun adbdTcpPort(): Int? = LoopbackPorts.parse(getSystemProperty("service.adb.tcp.port"))

    /**
     * [isOwnLoopbackListenerOpen] for a decision that CLEARS state (rv-g05b-r1 L2): null when the port property cannot be read at all,
     * so only a positive reading of "not our listener" counts as closed. A property read, no ADB I/O.
     */
    internal fun ownLoopbackListenerOpenOrUnknown(context: Context): Boolean? {
        val raw = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "service.adb.tcp.port") as? String
        }.getOrNull() ?: return null
        return runCatching { LoopbackPorts.isOursOrUnknown(AppPreferences(context).getLoopbackAdbPort(), raw) }.getOrNull()
    }

    /**
     * Whether adbd is actually running, from Android's own `init.svc.adbd`.
     *
     * The switch settings are not evidence of this: turning USB debugging off stops adbd while Wireless
     * debugging still reads on (#39). Any app may read this property (`allow domain
     * init_service_status_prop`), unlike `service.adb.tls.port`.
     */
    fun adbdState(): AdbdState = AdbdState.of(getSystemProperty("init.svc.adbd"))

    /** The raw `init.svc.adbd` string, for logs: the enum folds "restarting", "" and an unreadable property into UNKNOWN. */
    fun adbdRawForReport(): String = getSystemProperty("init.svc.adbd")

    /** The enum and the raw string together, e.g. `STOPPED(raw=stopped)`, for the always-on lines. */
    fun adbdDescribedForReport(): SafeLine {
        val raw = adbdRawForReport()
        return SafeLine.of(AdbLines.ADBD_DESCRIBED, Arg.code(AdbdState.of(raw)), Arg.svcState(raw))
    }

    private val traceGate = TraceGate(now = { SystemClock.elapsedRealtime() })
    private val connectTraceGate = TraceGate(now = { SystemClock.elapsedRealtime() }, maxPerWindow = 10)
    private val readFailures = OnceLog()
    private val decisionLog = OnChangeLog(now = { SystemClock.elapsedRealtime() })
    internal fun forgetDecisionLogForTest() = decisionLog.forget()

    /** Tests only: the revival's trace gates start empty (see [TraceGate.resetForTest]: Robolectric's clock never refills their windows). */
    internal fun forgetTraceGatesForTest() {
        traceGate.resetForTest()
        connectTraceGate.resetForTest()
    }

    /**
     * An enable / release / disable decision of Wireless debugging with its reason, always in the transport timeline (BabApps #419),
     * written when the decision at this [site] changes. Never put a network name, serial or address in [text].
     */
    internal fun decision(context: Context, site: String, value: String, text: SafeLine) {
        SetupLog.i(SetupTag.ADB_SHELL, text)
        if (site == RELEASE_SITE) lastReleaseDecisionLine = text
        if (decisionLog.shouldLog(site, value)) runCatching { TransportTimeline.event(context, text) }
    }

    private const val RELEASE_SITE = "release"

    /** The last Wireless debugging release decision this process made (G06-D, #366: a fact the death-streak line carries), or null before one. */
    @Volatile
    internal var lastReleaseDecisionLine: SafeLine? = null

    /** Debug-log [text] and, if the gate admits it, also write it to the always-on timeline. [key] is what makes two lines "the same". */
    private fun trace(context: Context, key: String, text: SafeLine, always: Boolean = false, gate: TraceGate = traceGate) {
        SetupLog.i(SetupTag.ADB_SHELL, text)
        if (gate.admit(key, always)) runCatching { TransportTimeline.event(context, text) }
    }

    /** A read that threw and was turned into its default: say so once, so it does not pass for a real answer. */
    internal fun logReadFailureOnce(context: Context, what: String, e: Throwable) {
        val cause = TraceText.failureCause(e)
        val causeText = cause.render()
        val whatWord = AdbWords.readName(what)
        if (readFailures.firstTime("$what|$causeText")) {
            trace(context, "read-failed:$what:$causeText", SafeLine.of(AdbLines.RD_FAILED, whatWord, Arg.line(cause)), always = true)
        }
    }

    /** What the last [enableWirelessDebugging] call's gate said, for the lines that follow a failed enable. */
    @Volatile private var lastEnableGate: SafeLine = SafeLine.of(AdbLines.EG_NOT_ASKED)

    /**
     * `init.svc.mdnsd` as Android reports it, for the debug report — "(unset)" when the ROM has no such
     * service. adbd advertises Wireless debugging's connect port through this old `mdnsd`; a ROM where it is
     * missing or stopped pairs fine but is never found by mDNS (#65).
     */
    fun mdnsdStateForReport(): String = getSystemProperty("init.svc.mdnsd").ifBlank { "(unset)" }

    /**
     * Brings adbd back when a debugging switch says it should be up and it is not. Blocking; call off the
     * main thread.
     *
     * Switching a user's Wireless debugging off and on again ends with it on, as they left it, and its
     * ownership is put back exactly — so #30's rule (never take away a switch the user set) still holds.
     *
     * @return what was decided, for the caller's log.
     */
    fun reviveAdbdIfStopped(
        context: Context,
        reason: String,
        /** False where CallVault must not switch Wireless debugging on from off — Shizuku mode. */
        mayEnable: Boolean = true,
    ): AdbdRevival {
        val cause = AdbWords.cause(reason)
        // Bounded entry (review): the launcher calls this at a call start, and a cycle holds the lock ~10 s.
        // Busy means someone else is already reviving; proceed without a revival rather than queue behind it.
        return reviveLock.withLockOrElse(
            onBusy = { holder ->
                trace(
                    context, "revival-busy",
                    SafeLine.of(
                        AdbLines.RV_BUSY, cause, Arg.ms(REVIVE_ENTRY_WAIT_MS),
                        holder?.let { Arg.threadName(it) } ?: AdbWords.word(AdbLines.RV_NO_HOLDER),
                    ),
                )
                AdbdRevival.NOTHING
            },
        ) { reviveLocked(context, reason, mayEnable) }
    }

    private fun reviveLocked(context: Context, reason: String, mayEnable: Boolean): AdbdRevival {
        val cause = AdbWords.cause(reason)
        var streak = AdbdStoppedStreak(checks = 1, stoppedForMs = 0)
        var lastInputs: SafeLine = SafeLine.of(AdbLines.WORD_EMPTY)
        var lastReason = ""
        var lastRawAdbd = ""
        fun decideNow(): AdbdRevival {
            val prefs = AppPreferences(context)
            // A switch we may borrow is not a switch that blocks revival: after a reboot the listener is
            // always gone, and refusing here was the second of the three gates that deadlocked a phone on
            // 2026-09-19. See [LoopbackBorrowPolicy].
            val userOff = (prefs.wasWirelessDebuggingTurnedOffByUser() || userOffPending.isPending() || WdWaiting.isWaiting(context)) &&
                !prefs.isWirelessDebuggingEnforced() &&
                !mayBorrowWirelessDebugging(context)
            val usbOn = isUsbDebuggingEnabled(context)
            // The shell's read where the app's is redacted (QPR3): a hidden ON is not an off. With nothing to ask it is UNKNOWN, a separate input.
            val wdState = WirelessDebuggingReading.state(context)
            val wdOn = wdState == WdState.ON
            val wdUnknown = wdState == WdState.UNKNOWN || wdState == WdState.NO_INFO
            val wifi = WifiState.of(context)
            val grant = hasWriteSecureSettings(context)
            // Asked every time, not cached: the point of the check is to catch a `init.svc.adbd`
            // reading that has gone stale in the seconds since, which a cached answer would share.
            val shizuku = runCatching { ShizukuBackend.probe() }
                .onFailure { logReadFailureOnce(context, "ShizukuBackend.probe", it) }
                .getOrDefault(ShizukuProbe(false, "probe failed"))
            val rawAdbd = adbdRawForReport()
            // #391: the ledger's last known change is our own off (only mayReleaseOwnOn writes one) and the user does not want it off.
            val ledger = WdLedger.of(context)
            val releasedByUs = ledger.lastChangeIfKnown().let { it != null && it.value == 0 && it.by == WdActor.OURS } && ledger.wish != UserWdWish.WANTS_OFF
            val verdict = AdbdRevivalWiring.decide(
                RevivalReads(
                    adbdRaw = rawAdbd,
                    usbOn = usbOn,
                    usbSource = usbDebuggingSource(context),
                    wirelessDebuggingOn = wdOn,
                    wdUnknown = wdUnknown,
                    wifi = wifi,
                    hasGrant = grant,
                    callerMayEnable = mayEnable,
                    userTurnedWirelessDebuggingOff = userOff,
                    shizuku = shizuku,
                    mode = prefs.getPrivilegedMode(),
                    streak = streak,
                    autoBlocked = AutoBlocker.isBlocking(context),
                    wdReleasedByUs = releasedByUs,
                    wdUnknownEnableSpent = wdUnknownEnableSpent.get(),
                    loopbackArmed = isLoopbackArmed(context),
                ),
            )
            val decision = verdict.decision
            // Inputs for the log: which switch said what, and where the USB answer came from (GH89-2).
            lastReason = decision.reason.text
            lastRawAdbd = rawAdbd
            lastInputs = verdict.line
            if (shizuku.answers && AdbdState.of(rawAdbd) == AdbdState.STOPPED) {
                // Which Shizuku answered, the mode, and what was decided: always on, so a report shows it with debug logging off (#413).
                // N2-036: the line carries the uid; only a parsed uid 0 (root) is not a veto, an unreadable identity keeps it.
                trace(
                    context, "shizuku-answers:${decision.reason}:${decision.revival}:${shizuku.identity}",
                    SafeLine.of(
                        AdbLines.RV_SHIZUKU_ANSWERS, AdbWords.shizukuIdentity(shizuku.identity), Arg.code(AdbdState.of(rawAdbd)), Arg.code(prefs.getPrivilegedMode()),
                        Arg.line(ShizukuVeto.line(shizuku.uid, shizuku.identity)), Arg.code(decision.revival), AdbWords.reason(decision.reason),
                        AdbWords.word(if (decision.reason == AdbdRevivalReason.SHIZUKU_SERVER_ANSWERS) AdbLines.RV_VETO_KEPT else AdbLines.RV_VETO_NOT_DECIDING),
                    ),
                    always = true,
                )
            }
            // A switch-free launch (pairing probe, open-port path) never writes the switch, in either direction (only undo switches we set).
            val effective = AdbdRevivalPolicy.forSwitchFreeLaunch(decision.revival, wirelessDebuggingEnableAllowed())
            if (effective != decision.revival) {
                trace(context, "switch-free-skip:${decision.revival}", SafeLine.of(AdbLines.RV_SWITCH_FREE, Arg.code(decision.revival), cause, Arg.line(lastInputs)), always = true)
            }
            return effective
        }
        // One revival at a time. The switch observer and the keep-alive both reach here within milliseconds of
        // USB debugging going off; seen on the emulator, both switched Wireless debugging on at once. The second
        // now waits, looks again, and finds adbd running.
        streak = observeAdbd()
        // A cycle drops the recorder and restarts adbd: never during a call, never behind a connected recorder, and
        // not again soon after one that did not bring adbd back (M4, H2). Asked before AND after the settle wait.
        var cycleDuringCall = false
        fun vetoCycle(): Boolean {
            // An unreadable call state counts as a call (design §2.1): null, never false.
            val call = runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(context) }
                .onFailure { logReadFailureOnce(context, "CallInProgressGate.isCallInProgress", it) }
                .getOrNull()
            val connected = com.baba.callvault.server.RecorderConnection.isConnected
            // N2-010: asked only when a call (or an unreadable one) would veto; a cycle then drops nothing at all.
            val nothing = call != false && !connected && nothingToProtectNow(context)
            val blocked = AdbdCycleGuard.blockLine(callInProgress = call, recorderConnected = connected, nothingToProtect = nothing)
            cycleDuringCall = blocked == null && call != false
            if (blocked != null) {
                trace(context, "veto-guard:$blocked", SafeLine.of(AdbLines.RV_VETO_GUARD, cause, Arg.line(blocked), Arg.line(lastInputs)))
                return true
            }
            val now = SystemClock.elapsedRealtime()
            revivalBackoff.blockLine(now)?.let { why ->
                trace(context, "veto-backoff:$why", SafeLine.of(AdbLines.RV_VETO_BACKOFF, cause, Arg.line(why), Arg.line(lastInputs)))
                return true
            }
            return false
        }
        var decision = decideNow()
        if (decision == AdbdRevival.CYCLE_WIRELESS_DEBUGGING && vetoCycle()) return AdbdRevival.NOTHING
        if (decision == AdbdRevival.ENABLE_WIRELESS_DEBUGGING || decision == AdbdRevival.CYCLE_WIRELESS_DEBUGGING) {
            // Let a USB change that may still be running finish first, then look again. Starting adbd inside
            // it loses a race measured on the emulator (24 ms wide): init stops the adbd we just started.
            // Every caller can reach here within milliseconds of the change — the keep-alive's binder-death
            // relaunch does — so the wait lives here rather than in any one caller.
            Thread.sleep(REVIVE_SETTLE_MS)
            decision = decideNow()
            if (decision == AdbdRevival.CYCLE_WIRELESS_DEBUGGING && vetoCycle()) return AdbdRevival.NOTHING
        }
        var cycleOffResult: SafeLine = SafeLine.of(AdbLines.RV_OFF_NOT_WRITTEN)
        var cycleReadBack: SafeLine = TraceText.readBack(null)
        var cycleEnabledOk = false
        var ourEnableWrote = false
        when (decision) {
            AdbdRevival.NOTHING -> {
                // Worth saying only when it looked like it needed reviving. Names the branch the policy really
                // took and its inputs: the old line blamed a Shizuku server on phones that have none (GH89-2).
                val now = AdbdState.of(lastRawAdbd)
                if (now == AdbdState.STOPPED) {
                    trace(context, "nothing:stopped:$lastReason", SafeLine.of(AdbLines.RV_NOTHING_STOPPED, cause, Arg.line(lastInputs)))
                } else if (now == AdbdState.UNKNOWN) {
                    // Once per change of the raw value, not per tick: UNKNOWN is also what "restarting" and an unreadable property read as.
                    trace(context, "nothing:unknown:$lastRawAdbd", SafeLine.of(AdbLines.RV_NOTHING_UNKNOWN, cause, Arg.svcState(lastRawAdbd), Arg.line(lastInputs)))
                }
                return decision
            }
            AdbdRevival.NEEDS_WIFI, AdbdRevival.NO_GRANT -> {
                trace(context, "cannot:$decision:$lastReason", SafeLine.of(AdbLines.RV_CANNOT, cause, Arg.code(decision), Arg.line(lastInputs)))
                return decision
            }
            AdbdRevival.ENABLE_WIRELESS_DEBUGGING -> {
                trace(context, "enable:$lastReason", SafeLine.of(AdbLines.RV_ENABLE, cause, Arg.line(lastInputs)))
                // #391/#262: the switch-on over an unreadable switch is written once per stop; a running adbd frees it again (observeAdbd).
                if (lastReason == AdbdRevivalReason.USB_ON_STUCK_WD_UNKNOWN.text) wdUnknownEnableSpent.set(true)
                val enabledOk = enableWirelessDebugging(context)
                ourEnableWrote = enabledOk
                trace(context, "enable-result:$enabledOk:$lastEnableGate", SafeLine.of(AdbLines.RV_ENABLE_RESULT, Arg.flag(enabledOk), Arg.line(lastEnableGate)))
            }
            AdbdRevival.CYCLE_WIRELESS_DEBUGGING -> {
                trace(context, "cycle-start", SafeLine.of(AdbLines.RV_CYCLE_START, cause, Arg.line(lastInputs)), always = true)
                // N2-010: the writer's own call veto is lifted for this cycle only while a fresh look still finds nothing to protect, at each write.
                if (cycleDuringCall) trace(context, "cycled-during-call", SafeLine.of(AdbLines.RV_CYCLED_DURING_CALL), always = true)
                val cycle = if (cycleDuringCall) AdbSettingsWriter.liftingCallVeto({ nothingToProtectNow(context) }) { runWdCycle(context, WD_CYCLE_OFF_MS) }
                else runWdCycle(context, WD_CYCLE_OFF_MS)
                cycleOffResult = cycle.offLine
                if (!cycle.proceed) {
                    trace(context, "cycle-not-started:${cycle.offText}", SafeLine.of(AdbLines.RV_CYCLE_NOT_STARTED, cause, Arg.line(cycle.offLine), Arg.line(lastInputs)), always = true)
                    return AdbdRevival.NOTHING
                }
                cycleReadBack = cycle.readBackLine
                cycleEnabledOk = cycle.enabledOk
                if (!cycleEnabledOk) {
                    SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CYCLE_NOT_BACK_ON_AFTER, cause))
                }
            }
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + ADBD_REVIVE_WAIT_MS
        while (adbdState() != AdbdState.RUNNING && android.os.SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(250)
        }
        val rawAfter = adbdRawForReport()
        val after = AdbdState.of(rawAfter)
        // A switch-on of ours that adbd did not follow is Samsung Auto Blocker's signature (BabApps #418); a running adbd
        // proves it is not blocking. The verdict itself is the policy's: a symptom alone never claims it.
        if (AutoBlockerPolicy.isSymptom(ourEnableWrote || cycleEnabledOk, after)) {
            AutoBlocker.noteSymptom(context, SafeLine.of(AdbLines.RV_AB_SYMPTOM, cause, Arg.svcState(rawAfter)))
            runCatching { AutoBlockerNotice.evaluate(context) } // the user hears at once, not at the next tick
                .onFailure { logReadFailureOnce(context, "AutoBlockerNotice.evaluate", it) }
        } else if (after == AdbdState.RUNNING) {
            AutoBlocker.noteRecorderAlive(context)
        }
        if (decision == AdbdRevival.CYCLE_WIRELESS_DEBUGGING) {
            revivalBackoff.onCycleEnded(SystemClock.elapsedRealtime(), adbdRunning = after == AdbdState.RUNNING)
            trace(
                context, "cycle-end",
                SafeLine.of(
                    AdbLines.RV_CYCLE_END, Arg.code(after), Arg.svcState(rawAfter), Arg.line(cycleOffResult), Arg.line(cycleReadBack),
                    Arg.line(lastEnableGate), Arg.flag(cycleEnabledOk),
                    revivalBackoff.blockLine(SystemClock.elapsedRealtime())?.let { Arg.line(it) } ?: AdbWords.word(AdbLines.RV_ALLOWED),
                ),
                always = true,
            )
        } else {
            // Said in the timeline too (BabApps #419): what a revival ended with, once per change.
            decision(context, "revival-after", "$decision|$after", SafeLine.of(AdbLines.RV_AFTER, Arg.code(decision), cause, Arg.code(after)))
        }
        return decision
    }

    /**
     * Records one look at adbd for the stopped streak and the back-off, and returns the streak. Called by every
     * revival and by the keep-alive tick, so a running adbd clears a streak that only sightings would keep (H1).
     */
    fun observeAdbd(): AdbdStoppedStreak {
        val state = adbdState()
        val now = SystemClock.elapsedRealtime()
        if (state == AdbdState.RUNNING) wdUnknownEnableSpent.set(false)
        if (state == AdbdState.RUNNING) revivalBackoff.onRunningSeen(now) else revivalBackoff.onNotRunningSeen()
        return adbdStoppedTracker.observe(state, now)
    }

    /**
     * How long adbd has read stopped without a gap between looks (R1), for the waits; 0 when it does not read stopped.
     * Not the streak the cycle decision uses: that one survives gaps up to [AdbdStoppedTracker.STALE_GAP_MS].
     */
    internal fun adbdStoppedForMs(): Long {
        observeAdbd()
        return adbdStoppedTracker.continuousStoppedMs
    }

    /** True when adbd has read stopped long enough that waiting for it (or its mDNS service) is pointless (M1). */
    internal fun adbdPersistentlyStopped(): Boolean {
        val continuous = adbdStoppedForMs()
        return StoppedAdbdWaits.persistentlyStopped(adbdState(), continuous)
    }

    private val revivalBackoff = AdbdRevivalBackoff()

    /** #391/#262: the one switch-on over an unreadable Wireless debugging was written during this stop; cleared when adbd reads running. */
    private val wdUnknownEnableSpent = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Tests only: a fresh back-off and a fresh "one switch-on per stop" (both are process-wide). */
    internal fun forgetRevivalStateForTest() {
        revivalBackoff.resetForTest()
        wdUnknownEnableSpent.set(false)
    }

    /**
     * N2-010 (design §2.1): whether a cycle now could drop anything. Read fresh at every ask: adbd's property, the held binder, a bounded
     * ping (never under a lock that a call start waits on: the revive lock is not one), the local-fallback lease and the app-call session.
     */
    internal fun nothingToProtectNow(context: Context): Boolean {
        // A held binder is something to protect already: no ping (round 2, L3: a ping transacts, and this can run under the launcher's lock).
        if (com.baba.callvault.server.RecorderConnection.isConnected) return false
        val ping: RecorderReach.Ping = RecorderReach.ping()
        // Round 4: a timeout says its bound, so it never reads like DEAD or NO_BINDER.
        val boundMs: Long = RecorderReach.PING_CAP_MS
        if (!ping.alive) {
            trace(
                context, "ping:${ping.name}",
                if (ping == RecorderReach.Ping.TIMED_OUT) SafeLine.of(AdbLines.RV_PING_TIMED_OUT, Arg.code(ping), Arg.ms(boundMs)) else SafeLine.of(AdbLines.RV_PING, Arg.code(ping)),
            )
        }
        return NothingToProtect.of(
            adbd = adbdState(),
            recorderConnected = com.baba.callvault.server.RecorderConnection.isConnected,
            recorderPingAlive = ping.alive,
            localFallbackActive = com.baba.callvault.services.recording.LocalFallbackLease.shared.active,
            voipSessionActive = runCatching { com.baba.callvault.services.recording.VoipRecordingCoordinator.isRecording }.getOrDefault(true),
        )
    }

    /** The off half of the revival cycle: whether to go on to the on half, and what to say about the write. */
    internal data class CycleOff(val proceed: Boolean, val line: SafeLine) {
        val text: String get() = line.render()
    }

    internal data class WdCycle(val proceed: Boolean, val offLine: SafeLine, val readBackLine: SafeLine, val enabledOk: Boolean) {
        val offText: String get() = offLine.render()
        val readBack: String get() = readBackLine.render()
    }

    /**
     * The revival cycle's two halves: Wireless debugging off, a wait, and on again. The on half carries the "own cycle" token:
     * it puts back a switch this very cycle turned off, which no unreadable observer event may turn into "the user's off".
     */
    internal fun runWdCycle(context: Context, offWaitMs: Long): WdCycle {
        val ours = AppPreferences(context).wasWirelessDebuggingEnabledByUs()
        // It reads on right now, so a saved "the user turned it off" is stale; left set, the enable below
        // is refused and the cycle ends with adbd stopped (C99).
        // Cleared only when the switch reads on AND the user is the one who switched that on: another tool's or an unknown on never moves the wish (BabApps #434).
        if (StaleWdOffFlag.shouldClear(AppPreferences(context).wasWirelessDebuggingTurnedOffByUser(), WirelessDebuggingReading.state(context) == WdState.ON && WdLedger.of(context).onOwner == WdActor.USER)) {
            AppPreferences(context).setWirelessDebuggingTurnedOffByUser(false)
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.STALE_USER_OFF_CLEARED))
        }
        val off = cycleOffWrite(context)
        if (!off.proceed) return WdCycle(false, off.line, TraceText.readBack(null), false)
        if (offWaitMs > 0) Thread.sleep(offWaitMs)
        // A ROM that ignores the 0 leaves it on; the enable below then answers ALREADY_ON and writes nothing.
        val readBack = TraceText.readBack(WirelessDebuggingReading.rawApp(context))
        // Round 2 (M4): the on half puts back the off this very cycle wrote, so it can drop nothing: a call that started meanwhile, or adbd
        // reading RUNNING again, never leaves our own off standing. Only the off half is gated.
        val enabledOk = AdbSettingsWriter.liftingCallVeto({ true }, why = AdbSettingsWriter.LiftWhy.ON_HALF_PUTS_BACK_OUR_OWN_OFF) {
            asOwnCycle { enableWirelessDebugging(context) }
        }
        if (!enabledOk) SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CYCLE_NOT_BACK_ON))
        // enableWirelessDebugging records the switch as ours; it was not necessarily.
        AppPreferences(context).setWirelessDebuggingEnabledByUs(ours)
        return WdCycle(true, off.line, readBack, enabledOk)
    }

    /**
     * Switches Wireless debugging off to restart a stuck adbd (the Honor recovery). Only the app's own write is used: a
     * shell connection dies with adbd, so a switch-off made that way could not be followed by the switch-on. On a build
     * that refuses the app's own write the cycle is not started at all, nothing is changed, and the user is asked to flip
     * the switch (BabApps #407). A write that failed for another reason goes on as it always did: the ROM may still have
     * switched it.
     */
    internal fun cycleOffWrite(context: Context): CycleOff {
        // Round 2 (M2): every writer checks Samsung Auto Blocker right here, not only its callers.
        if (AutoBlocker.isBlocking(context)) return CycleOff(false, SafeLine.of(AdbLines.CY_AB_BLOCKING))
        markOwnWirelessDebuggingWrite(0)
        val result = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0", WritePlan.APP_ONLY)
        return when (result.outcome) {
            WriteOutcome.WRITTEN -> {
                WirelessDebuggingReading.recordOff(context, nonUser = true) // our own switch-off
                CycleOff(true, SafeLine.of(AdbLines.CY_WRITE_OK))
            }
            WriteOutcome.BLOCKED -> {
                unmarkOwnWirelessDebuggingWrite(0)
                AdbWriteBlockNotice.askToSwitchOn(context, WdAsk.CYCLE)
                CycleOff(false, SafeLine.of(AdbLines.CY_REFUSES, AdbWords.trail(result.trail)))
            }
            WriteOutcome.REFUSED_CALL -> {
                unmarkOwnWirelessDebuggingWrite(0)
                CycleOff(false, SafeLine.of(AdbLines.CY_CALL))
            }
            WriteOutcome.ALREADY_SET -> {
                // Already off, and not by us: the cycle's on half would switch it on against whoever turned it off.
                unmarkOwnWirelessDebuggingWrite(0)
                CycleOff(false, SafeLine.of(AdbLines.CY_ALREADY_OFF, AdbWords.trail(result.trail)))
            }
            WriteOutcome.FAILED -> {
                SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CYCLE_OFF_FAILED, AdbWords.trail(result.trail)))
                CycleOff(true, SafeLine.of(AdbLines.CY_WRITE_FAILED, AdbWords.trail(result.trail)))
            }
        }
    }

    private const val REVIVE_ENTRY_WAIT_MS = 2_000L

    /** Counts consecutive stopped readings of adbd across revival calls (GH89-1). Thread-safe. */
    private val adbdStoppedTracker = AdbdStoppedTracker()

    /** Where the USB-debugging answer came from, for the revival log: the raw setting and the shell's own read. */
    private fun usbDebuggingSource(context: Context): String =
        "setting=${if (usbDebuggingSettingSaysOn(context)) 1 else 0}, shellRead=${UsbDebuggingShellRead.current()}"

    /** Serialises [reviveAdbdIfStopped]. Its own lock, so a revival never blocks unrelated ADB work. */
    private val reviveLock = BoundedEntryLock(REVIVE_ENTRY_WAIT_MS)

    /** BabApps #554: the R5r sync and the trust recovery run under the same lock as every other switch write; null when busy. */
    internal fun <T> withReviveLockIfFree(block: () -> T): T? = reviveLock.withLockIfFree(onBusy = { null }) { block() }

    /** BabApps #554 M-6: the enable gate every 1 of ours passes (R5r's sync writes one too). */
    internal fun wifiEnableGate(context: Context): WirelessDebuggingEnable = enableGate(context, AppPreferences(context), mayBorrowWirelessDebugging(context))

    /** BabApps #554: why the last [approveCurrentNetworkIfWanted] did not approve (the enable gate's word); null when it tried. */
    @Volatile internal var lastWifiApproveSkip: WirelessDebuggingEnable? = null

    /** A system property for the always-on report; "" when the app cannot read it. */
    internal fun systemPropertyForReport(key: String): SafeLine {
        val value = unreadableProps.get(key) { getSystemProperty(it) }
        return if (value.isBlank()) SafeLine.of(AdbLines.UNREADABLE) else SafeLine.of(AdbLines.SYSTEM_PROPERTY, Arg.usbFunctions(value))
    }

    private val unreadableProps = UnreadablePropCache()

    /** Reads a system property via the hidden `SystemProperties.get` (reflection; public SDK-safe). */
    internal fun getSystemProperty(key: String): String = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, key) as? String ?: ""
    }.getOrDefault("")

    /**
     * Wireless-Debugging bootstrap: enable WD if the OEM turned it off, mDNS-discover the connect port,
     * connect, settle. This is the ONLY path that writes `adb_wifi_enabled=1`. Used by the non-offline
     * recording path and by [armLoopbackIfNeeded] for the one-time base connection it needs to arm the
     * loopback listener (arming inherently needs a transport once).
     *
     * Holds [connectLock] — where both are held it is always acquired AFTER [heavyAdbLock], matching
     * every other lock site (heavy → connect), so no inversion. Its entry wait is bounded too: the arming
     * path calls this while holding [heavyAdbLock], so queueing forever here froze every ADB user.
     */
    private fun connectViaWirelessDebugging(context: Context): Boolean =
        connectViaWirelessDebuggingWithReason(context) == BaseConnect.CONNECTED

    /**
     * A refused Wireless-debugging connect: a pairing refusal is counted only against a pairing that a connect proved, and not while a
     * recorder runs (G04-C, #399, N2-102); any other refusal is never counted.
     */
    internal fun settleConnectRefusal(context: Context, pairingRequired: Boolean, recorderConnected: Boolean): BaseConnect {
        if (!pairingRequired) return BaseConnect.CONNECT_REFUSED
        PairingProof.recordRefusal(context, recorderConnected = recorderConnected)
        return BaseConnect.PAIRING_REQUIRED
    }

    /** Why the Wireless-debugging bootstrap did or did not produce a connection. */
    internal enum class BaseConnect {
        CONNECTED,
        NEEDS_WIRELESS_DEBUGGING,
        /** Wireless debugging is off and there is no Wi-Fi to turn it on over. */
        NO_WIFI,
        /** We switched it on and Android switched it straight back off — typically an untrusted network. */
        WIRELESS_DEBUGGING_REFUSED,
        NO_ADB_SERVICE,
        CONNECT_REFUSED,
        /** adbd refused our key: Android has forgotten CallVault's pairing (issue #43), or a TLS blip. */
        PAIRING_REQUIRED,
        /** Another connect held [connectLock] past [CONNECT_ENTRY_WAIT_MS]; this attempt did not run. */
        CONNECT_LOCK_BUSY,
    }

    /**
     * One short Wireless-debugging connect for the lost-pairing probe (review C130 fix round): never writes the switch, never
     * dials classic adbd tcp (so it cannot cause "Allow USB debugging?"), never waits for the connect lock. True when a
     * connection exists; false when refused or nothing answered; null when the lock was busy. A success records the pairing as
     * working (inside the connect) and leaves the connection for the ordinary relaunch to use.
     */
    fun probePairing(context: Context, connectBudgetMs: Long, isCancelled: () -> Boolean = { false }): Boolean? =
        connectLock.withLockIfFree(onBusy = { null }) {
            val mgr = AdbConnectionManager.getInstance(context)
            mgr.isConnected || connectWithoutEnabling(context, mgr, connectBudgetMs, isCancelled)
        }

    /** The typed refusal ([BaseConnect.WIRELESS_DEBUGGING_REFUSED]) is reported to whoever asked for the capture on this thread ([RefusalCapture]). */
    private fun noteWirelessDebuggingRefused() { RefusalCapture.note() }

    internal fun connectViaWirelessDebuggingWithReason(context: Context): BaseConnect =
        connectLock.withLockOrElse(
            onBusy = { logConnectBusy(ConnectEntry.WD_CONNECT, it); BaseConnect.CONNECT_LOCK_BUSY },
            onStopped = { logConnectStopped(ConnectEntry.WD_CONNECT); BaseConnect.CONNECT_LOCK_BUSY },
        ) {
            connectViaWirelessDebuggingLocked(context)
        }.also { noteBaseConnect(context, it) }

    /**
     * Feeds [ConnectServiceBackoff]: a run of "no connect service" slows the keep-alive; a connection ends it.
     * Every other outcome (lock busy, refused, no Wi-Fi…) says nothing about whether the service exists.
     */
    private fun noteBaseConnect(context: Context, outcome: BaseConnect) {
        when {
            ConnectServiceBackoff.feedsBackoff(outcome) -> {
                NoServiceCapture.note()
                ConnectServiceBackoff.shared.recordNoService(android.os.SystemClock.elapsedRealtime())
            }
            outcome == BaseConnect.CONNECTED ->
                if (ConnectServiceBackoff.shared.recordConnected()) {
                    TransportTimeline.event(context, SafeLine.of(AdbLines.CN_BACKOFF_ENDED))
                }
        }
    }

    private fun connectViaWirelessDebuggingLocked(context: Context): BaseConnect {
        val mgr = AdbConnectionManager.getInstance(context)
        if (mgr.isConnected) return BaseConnect.CONNECTED
        // Re-enable Wireless debugging if the OEM turned it off on reboot (needs WRITE_SECURE_SETTINGS).
        if (WirelessDebuggingReading.state(context) != WdState.ON) {
            // A 0 is not proof: Android 17 can hide the switch from apps while it is on, and the enable below
            // needs a grant that only a first connect brings (C115, GitHub #40). Look for a port first, writing
            // nothing. If WD is really off nothing answers and we fall through to the rules below, unchanged.
            if (connectWithoutEnabling(context, mgr)) return BaseConnect.CONNECTED
            if (!enableWirelessDebugging(context)) {
                if (WifiState.of(context) == WifiState.NOT_CONNECTED) return BaseConnect.NO_WIFI
                trace(
                    context, "enable-failed-after-look:$lastEnableGate",
                    SafeLine.of(AdbLines.EG_ENABLE_FAILED, Arg.line(lastEnableGate), Arg.flag(hasWriteSecureSettings(context))),
                )
                return BaseConnect.NEEDS_WIRELESS_DEBUGGING
            }
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.WD_REENABLED))
            Thread.sleep(WD_START_WAIT_MS)
            // Read our own write back. AOSP's AdbDebuggingManager puts adb_wifi_enabled back to 0 when it
            // will not run Wireless debugging — no Wi-Fi, or a network the user has not trusted, where it
            // shows its own "Allow on this network?" prompt instead. Waiting 12 s for an mDNS service that
            // cannot exist is how #39 spent three minutes before giving up. We cannot read
            // service.adb.tls.port instead: SELinux gives it only to adbd and system_server.
            // Through the shell where the app's read is redacted: a hidden 0 after our own ON is not Android putting it back off.
            val readBack = WirelessDebuggingReading.stateWithRetry(context, attempts = 2, pauseMs = 500)
            if (readBack == WdState.OFF) {
                SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.WD_SWITCHED_BACK_OFF))
                noteWirelessDebuggingRefused()
                return BaseConnect.WIRELESS_DEBUGGING_REFUSED
            }
            // Unreadable (Android 17 hides it, Q04) is not a refusal: carry on to look for the port, as for a switch that reads on.
            if (readBack != WdState.ON) trace(context, "wd-readback-hidden", SafeLine.of(AdbLines.EG_HIDDEN))
        }
        // Last good port → mDNS → loopback search (#65: some ROMs never advertise the connect service).
        // The search runs under whatever locks the caller holds — heavyAdbLock on the launcher and
        // arming paths — but it is bounded (ConnectPortFinder.SCAN_BUDGET_MS) and runs at most once per
        // Wireless-debugging session, so it never adds more than that to a wait mDNS already imposed.
        val excluded = setOfNotNull(AppPreferences(context).getLoopbackAdbPort(), adbdTcpPort())
        val port = ConnectPortFinder.find(context, MDNS_TIMEOUT_MS, excluded, adbdState())?.port
            ?: return BaseConnect.NO_ADB_SERVICE
        // Bounded for the same reason as the loopback connect: this call runs the whole CNXN/AUTH
        // handshake with no timeout of its own, and it is reached from armLoopbackIfNeeded, which holds
        // heavyAdbLock throughout — so one stalled handshake here freezes every ADB operation in
        // the process. Seen on a fresh install (2026-07-30): onboarding's "Enabling off-Wi-Fi
        // recording…" spinner never returned, with eleven threads parked behind this lock.
        //
        // connect() also THROWS on an unpaired/unauthorised identity (AdbPairingRequiredException) or a
        // flaky TLS handshake (SSLProtocolException: CERTIFICATE_UNKNOWN). Callers branch on the
        // boolean — propagating crashed the app at onboarding's "Setup ADB" step — so it stays swallowed
        // to false inside the bounded worker.
        //
        // AdbPairingRequiredException is kept apart from the rest (issue #43): it is how Android's forgotten
        // pairing looks, and PairingLoss turns a run of them into "Pair again" on Home. Still a non-connection
        // to every caller, exactly as before.
        var pairingRequired = false
        val ok = connectBounded(context, SafeLine.of(AdbLines.CN_WHAT_WD_PORT, Arg.port(port)), onFailure = { pairingRequired = it is AdbPairingRequiredException }) {
            mgr.connect("127.0.0.1", port)
        }
        if (!ok) return settleConnectRefusal(context, pairingRequired, recorderConnected = RecorderConnection.isConnected)
        ConnectPortFinder.recordSuccess(context, port)
        Thread.sleep(settleMs())
        PairingLoss.recordConnected(context)
        AppPreferences(context).setAdbPaired(true)
        grantSecureSettingsIfNeeded(context)
        return BaseConnect.CONNECTED
    }

    /**
     * C115: `adb_wifi_enabled` reads off or absent, so try the connect port anyway — last good port, then a
     * short `_adb-tls-connect` window, then (if 127.0.0.1 is refused) the address mDNS resolved. **Never writes
     * the switch and never records ownership**, so the release path cannot later turn off something it did not
     * turn on, and a user-off switch stays off (nothing answers). Every try is logged with host:port.
     */
    private fun connectWithoutEnabling(
        context: Context,
        mgr: AdbConnectionManager,
        connectBudgetMs: Long = ConnectBeforeEnable.CONNECT_BUDGET_MS,
        isCancelled: () -> Boolean = { false },
    ): Boolean = runCatching {
        val adbd = adbdState()
        val wifi = WifiState.of(context)
        if (!ConnectBeforeEnable.shouldLook(adbd, wifi)) {
            trace(context, "look-skipped:$adbd:$wifi", SafeLine.of(AdbLines.CN_LOOK_SKIPPED, Arg.code(adbd), Arg.code(wifi)))
            return@runCatching false
        }
        var host: String? = null
        val step = ConnectBeforeEnable.runCancellable(
            isCancelled = isCancelled,
            look = {
                val excluded = setOfNotNull(AppPreferences(context).getLoopbackAdbPort(), adbdTcpPort())
                // The cheap last-good-port probe always runs; the mDNS window only if it did not just come up empty (M2).
                val found = ConnectPortFinder.lookForConnectPort(context, ConnectBeforeEnable.LOOK_MDNS_MS, excluded, adbd)
                if (found == null) {
                    trace(
                        context, "look-miss:${ConnectPortFinder.lastOutcome}",
                        SafeLine.of(
                            AdbLines.CN_LOOK_MISS, Arg.line(ConnectPortFinder.lastOutcome),
                            AppPreferences(context).getLastAdbConnectPort()?.let { Arg.port(it) } ?: AdbWords.word(AdbLines.WORD_NONE),
                        ),
                    )
                } else {
                    trace(context, "look-found:${found.port}", SafeLine.of(AdbLines.CN_LOOK_FOUND, Arg.port(found.port), AdbWords.source(found.source)))
                }
                found
            },
            connect = { found ->
                host = ConnectBeforeEnable.tryHosts(
                    mdnsHost = found.host,
                    hostOnly = found.hostOnly,
                    port = found.port,
                    totalBudgetMs = connectBudgetMs,
                    now = { SystemClock.elapsedRealtime() },
                    connect = { h, budget ->
                        SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.WD_TRYING_HOST, Arg.host(h), Arg.port(found.port), Arg.ms(budget)))
                        connectBounded(context, SafeLine.of(AdbLines.CN_WHAT_WD_HOST, Arg.host(h), Arg.port(found.port)), budgetMs = budget) { mgr.connect(h, found.port) }
                    },
                    // The cause is the one connectBounded just recorded for the attempt a "did not complete" line is about.
                    cause = { lastConnectFailure },
                    log = { line -> trace(context, "look-connect:$line", line, gate = connectTraceGate) },
                )
                if (host != null) {
                    trace(context, "look-connected:${found.port}", SafeLine.of(AdbLines.CN_LOOK_CONNECTED, Arg.port(found.port)), always = true)
                    ConnectPortFinder.recordSuccess(context, found.port)
                }
                host != null
            },
            settle = { Thread.sleep(settleMs()) },
            finish = {
                PairingLoss.recordConnected(context)
                AppPreferences(context).setAdbPaired(true)
                grantSecureSettingsIfNeeded(context)
            },
        )
        if (step == ConnectBeforeEnable.Step.CANCELLED_BEFORE_CONNECT || step == ConnectBeforeEnable.Step.CONNECTED_CANCELLED) {
            trace(context, "look-cancelled:$step", SafeLine.of(AdbLines.CN_LOOK_CANCELLED, Arg.code(step)), always = true)
        }
        step == ConnectBeforeEnable.Step.CONNECTED || step == ConnectBeforeEnable.Step.CONNECTED_CANCELLED
    }.onFailure {
        // Any failure here falls through to the enable rules, exactly as if nothing had answered.
        trace(context, "look-threw:${TraceText.failureCause(it)}", SafeLine.of(AdbLines.CN_LOOK_THREW, Arg.line(TraceText.failureCause(it))))
    }.getOrDefault(false)

    /**
     * Forces a fresh ADB connection: drops the current one (so a half-dead/stale connection that
     * still reports `isConnected` is discarded) then re-runs [ensureConnected] to rediscover the
     * mDNS port and reconnect. Used by the recorder-server launcher to recover from intermittent
     * "Stream closed" failures on the flaky wireless link.
     *
     * Call off the main thread. Holds [connectLock] for the same reason as [ensureConnected] (serialise
     * concurrent connect attempts), with the same bounded entry wait. Re-entrant with [ensureConnected]
     * (same thread).
     *
     * @return true if a live connection is up after the reconnect attempt.
     */
    fun forceReconnect(context: Context): Boolean =
        connectLock.withLockOrElse(onBusy = { logConnectBusy(ConnectEntry.FORCE_RECONNECT, it); false }, onStopped = { logConnectStopped(ConnectEntry.FORCE_RECONNECT); false }) {
            runCatching { AdbConnectionManager.getInstance(context).disconnect() }
                .onFailure { SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.FORCE_DISCONNECT_IGNORED, Arg.failure(it))) }
            ensureConnected(context)
        }

    /**
     * Drops the ADB connection WITHOUT reconnecting, to unblock a caller wedged on a half-dead socket.
     *
     * A socket in `CLOSE_WAIT` (adbd hung up, we never closed our end) leaves a stream read blocked with
     * no timeout. If that read is inside [com.baba.callvault.server.RecorderServerLauncher.ensureServerRunning]
     * the blocked thread also holds [heavyAdbLock], so every later ADB operation queues behind it.
     * Closing the connection from another thread is what lets the blocked one unwind and release the
     * lock — the same technique `probeShell` uses on its own hung read.
     *
     * **Deliberately does NOT take [connectLock], and this is the whole point.** The thread we are trying to
     * rescue is typically blocked *inside* [ensureConnected], which holds that lock — so a locked rescue
     * would wait on the very lock it exists to release, and deadlock (or, now, time out) instead of
     * recovering. Do not "tidy" this to match its neighbours.
     *
     * Does not reconnect either: whoever needs a connection builds a fresh one through
     * [ensureConnected], and reconnecting here would re-enter the code we are escaping.
     */
    fun dropConnection(context: Context) {
        // Bounded as well: `disconnect()` takes libadb's connection lock, and a caller parked inside the library
        // can hold that lock. On 2026-09-14 this call blocked 134 times in a row, so the keep-alive never learnt
        // its relaunches were failing. Stream opens are now bounded in [AdbConnectionManager], so the lock comes
        // back within seconds; this bound is for whatever else might still hold it.
        val worker = Thread {
            runCatching { AdbConnectionManager.getInstance(context).disconnect() }
                .onFailure { SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DROP_IGNORED, Arg.failure(it))) }
        }.apply { isDaemon = true; name = "cv-adb-drop" }
        worker.start()
        runCatching { worker.join(DROP_BUDGET_MS) }
        if (worker.isAlive) {
            SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DROP_STILL_BLOCKED, Arg.ms(DROP_BUDGET_MS)))
        }
    }

    /**
     * Opens an ADB shell stream for [command]. The full `shell:` prefix is added automatically.
     *
     * @param context App context.
     * @param command Shell command string (without the "shell:" prefix).
     * @return An [AdbStream] connected to the shell process.
     */
    fun openShell(context: Context, command: String): AdbStream =
        AdbConnectionManager.getInstance(context).openStream("shell:$command")

    /**
     * Polls a trivial shell round-trip until adbd actually answers, or [timeoutMs] elapses.
     *
     * On OnePlus, adbd RESTARTS on screen on/off transitions (even cable-out, WD off) — a TCP connect to
     * the loopback port can succeed while adbd is still mid-init, so firing the daemon-launch command then
     * lands on a dead shell and we wait out a full launch timeout for a binder that never comes. Verifying
     * a cheap `echo` round-trips first means we launch ONLY into a live shell — the daemon then boots
     * instantly. Cheap and bounded: each probe is one short shell exec; the daemon relaunch calls this
     * right before [RecorderServerLauncher.launchOnce].
     *
     * @return true once a shell command round-trips; false if none did within [timeoutMs].
     */
    fun waitForShellReady(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var probes = 0
        while (System.currentTimeMillis() < deadline) {
            probes++
            if (probeShell(context, SHELL_PROBE_CAP_MS)) {
                if (probes > 1) SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.LOOPBACK_SHELL_READY, Arg.count(probes)))
                return true
            }
            Thread.sleep(SHELL_PROBE_INTERVAL_MS)
        }
        SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.LOOPBACK_SHELL_NOT_READY, Arg.ms(timeoutMs), Arg.count(probes)))
        return false
    }

    /** True when the library still holds a live connection. The launcher asks this BEFORE connecting, to know a reused one (#212). */
    fun hasLiveConnection(context: Context): Boolean = AdbConnectionManager.getInstance(context).isConnected

    /**
     * One shell round-trip, HARD-CAPPED at [capMs] (the launcher's probe of a reused connection, #212). Runs the exec on a throwaway
     * daemon thread and joins with a timeout: if adbd is mid-restart the connection can half-open so the read never sees EOF, so we
     * close the stream (unblocking the read) and report "not ready" instead of hanging the caller. This is the fix for the stall the
     * un-bounded version caused on unplug.
     */
    fun probeShell(context: Context, capMs: Long): Boolean {
        val streamRef = java.util.concurrent.atomic.AtomicReference<AdbStream?>()
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val t = Thread {
            runCatching {
                val s = openShell(context, "echo $SHELL_PROBE_TOKEN")
                streamRef.set(s)
                // Read piece by piece and stop at the token: libadb 3.1.1 ends this read with "Stream closed."
                // (dropping the echo) or never ends it, so waiting for end-of-file called healthy shells not ready (C80).
                s.use {
                    if (ShellOutputRead.readInto(it.openInputStream(), StringBuffer()) { text -> text.contains(SHELL_PROBE_TOKEN) }) ok.set(true)
                }
            }
        }.apply { isDaemon = true; name = "cv-shell-probe" }
        t.start()
        t.join(capMs)
        if (t.isAlive) {
            runCatching { streamRef.get()?.close() } // unblock the hung read so the abandoned thread dies
            // No stream yet if it is still inside the open: interrupting is what gets it out of libadb's wait.
            t.interrupt()
            return false
        }
        return ok.get()
    }

    /**
     * Opens an ADB `exec:` stream for [command] — a RAW, PTY-less bidirectional stream. Use this
     * (not [openShell]) whenever binary data is streamed to a command's stdin: `shell:` allocates a
     * pseudo-terminal that performs newline translation and can truncate on certain bytes, corrupting
     * or prematurely closing a binary stream (e.g. an APK piped to `pm install -S`). `exec:` is the
     * same channel desktop `adb install` uses for exactly this reason.
     *
     * @param context App context.
     * @param command Command string (without the "exec:" prefix).
     * @return An [AdbStream] connected to the command with a raw binary I/O channel.
     */
    fun openExec(context: Context, command: String): AdbStream =
        AdbConnectionManager.getInstance(context).openStream("exec:$command")

    /**
     * Opens an ADB localabstract socket by [name]. The full `localabstract:` prefix is added automatically.
     *
     * @param context App context.
     * @param name    The abstract socket name (without the "localabstract:" prefix).
     * @return An [AdbStream] connected to the abstract socket.
     */
    fun openLocalAbstract(context: Context, name: String): AdbStream =
        AdbConnectionManager.getInstance(context).openStream("localabstract:$name")

    // ---- Off-WiFi recording: persistent classic-tcpip loopback listener (opt-in) ----

    /**
     * Attempts the persistent classic-tcpip loopback connection (`127.0.0.1:<port>`).
     *
     * Unlike Wireless Debugging this needs NO WiFi (loopback is always up) — but only works once the
     * port has been armed since the last reboot (see [armLoopbackIfNeeded]). Returns false FAST
     * (connection refused) when unarmed, so callers fall back to Wireless Debugging. libadb-android
     * reacts to the daemon's AUTH-vs-STLS message dynamically, so the same identity authenticates over
     * this plain RSA-AUTH port. Holds no lock itself — callers order locks (heavy → connect).
     */
    private fun connectLoopback(context: Context): Boolean = connectLoopbackWithin(context, CONNECT_BUDGET_MS)

    /** [connectLoopback] with its own per-port budget (the pairing refresh's is one second); the one-argument form stays for callers that find it by name. */
    private fun connectLoopbackWithin(context: Context, budgetMs: Long): Boolean {
        val ourPort = AppPreferences(context).getLoopbackAdbPort()
        val mgr = AdbConnectionManager.getInstance(context)
        // Another app (a Shizuku fork's TCP mode) may have moved adbd to its own port. Use that one rather
        // than re-arming ours: re-arming restarts adbd and stops that app, and its watchdog moves adbd back.
        for (port in LoopbackPorts.candidates(ourPort, adbdTcpPort())) {
            if (connectBounded(context, SafeLine.of(AdbLines.CN_WHAT_LOOPBACK, Arg.port(port)), budgetMs = budgetMs, probePort = port) { mgr.connect("127.0.0.1", port) }) {
                SetupLog.i(
                    SetupTag.ADB_SHELL,
                    SafeLine.of(if (port == ourPort) SetupLines.LOOPBACK_CONNECTED else SetupLines.LOOPBACK_CONNECTED_OTHER_APP, Arg.port(port)),
                )
                return true
            }
        }
        return false
    }

    /**
     * Runs an ADB [connect] under a hard time bound, because the library's connect has none.
     *
     * `AdbConnectionManager.connect` opens the socket and then waits out the whole ADB `CNXN`/`AUTH`
     * handshake. On this ROM `adbd` restarts on screen on/off transitions, and a TCP connect can succeed
     * against a listener whose `adbd` is mid-restart — so the handshake reply never arrives, the reader
     * dies, and nothing ever signals the waiter. The caller then parks **forever**, and because
     * [ensureConnected] holds [connectLock] and its callers hold [heavyAdbLock], it parks holding
     * both — freezing every ADB operation in the process.
     *
     * That is not hypothetical: on 2026-07-30 it cost a device ~16 hours of silently missed recordings
     * overnight, when the daemon was reaped while idle and every relaunch after the bad roll piled up
     * behind the parked thread. See `2026-07-30-keepalive-rewarm-latch-wedge.md`.
     *
     * The work runs on a throwaway daemon thread and is abandoned on timeout — the same technique
     * [probeShell] uses. Abandoning is safe *because it is a separate thread*: it never took
     * [connectLock], so the caller returning false releases both locks and the next attempt gets a
     * clean run. We also drop the connection so the stranded thread can unwind if it is able to.
     */
    private fun connectBounded(
        context: Context,
        what: SafeLine,
        onFailure: (Throwable) -> Unit = {}, budgetMs: Long = CONNECT_BUDGET_MS, probePort: Int? = null,
        connect: () -> Boolean,
    ): Boolean {
        val startedAt = android.os.SystemClock.elapsedRealtime(); val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val thrown = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val worker = Thread {
            runCatching { ok.set(connect()) }
                .onFailure { thrown.set(it); SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CONNECT_UNAVAILABLE, Arg.line(what), Arg.failure(it))); onFailure(it) }
        }.apply { isDaemon = true; name = "cv-adb-connect" }
        worker.start()
        runCatching { worker.join(budgetMs) }
        if (worker.isAlive) {
            lastConnectFailure = SafeLine.of(AdbLines.CN_NO_REPLY, Arg.ms(budgetMs))
            SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CONNECT_NO_HANDSHAKE, Arg.line(what), Arg.ms(budgetMs)))
            if (connectTraceGate.admit("connect-timeout:$what")) runCatching { TransportTimeline.event(context, SafeLine.of(AdbLines.CN_TIMEOUT_EVENT, Arg.line(what), Arg.line(lastConnectFailure))) }
            worker.interrupt() // the handshake waits interruptibly; out of it, the thread frees libadb's lock
            runCatching { AdbConnectionManager.getInstance(context).disconnect() }
            return false
        }
        if (ok.get()) {
            lastConnectFailure = SafeLine.of(AdbLines.WORD_NONE)
        } else {
            val cause = ConnectWhy.of(thrown.get(), android.os.SystemClock.elapsedRealtime() - startedAt, probePort)
            lastConnectFailure = cause.shown
            if (connectTraceGate.admit("connect-failed:$what:${cause.shown}")) {
                runCatching { TransportTimeline.event(context, SafeLine.of(AdbLines.CN_FAILED_EVENT, Arg.line(what), Arg.line(lastConnectFailure))) }
            }
        }
        return ok.get()
    }

    /** Why the most recent [connectBounded] did not connect; "none" when it did. Diagnostic only. */
    // Best-effort under concurrency: another connectBounded on another thread can overwrite it between the failure and the read.
    @Volatile private var lastConnectFailure: SafeLine = SafeLine.of(AdbLines.WORD_NONE)

    /**
     * Arms the persistent classic-tcpip loopback listener so future connects work OFF-WiFi.
     *
     * Opens the `tcpip:<port>` adb service → adbd restarts listening on `0.0.0.0:<port>` (reachable on
     * loopback, which is always up). Because the restart DROPS the live connection, this is disruptive
     * and must run only at a SAFE idle moment — NEVER while recording. It needs a base connection to arm
     * through, which comes via Wireless Debugging, so WiFi + WD must be available ONCE; after arming,
     * calls record off-WiFi until the next reboot (tcpip mode clears on reboot → re-arm on next
     * connectivity). No-op (returns true) if the loopback port is already armed and reachable.
     *
     * Lock order: takes [heavyAdbLock] FIRST, then the connect path acquires [connectLock] —
     * matching the recorder launcher's heavy→connect order so the two never deadlock.
     *
     * @return true if the loopback listener is armed and reachable after the call.
     */
    fun armLoopbackIfNeeded(context: Context): Boolean =
        armLoopbackIfNeededWithReason(context) == LoopbackArm.ARMED

    /**
     * As [armLoopbackIfNeeded], but says **why** it failed, so the screen can too.
     *
     * The old boolean forced one message for every failure — "connect to Wi-Fi once, then try from
     * Settings" — which names a cause nobody checked. mirror176 read it in #30 while sitting on Wi-Fi
     * with Wireless debugging already on, and it told him nothing except that CallVault was confused.
     *
     * It also takes the ADB lease for the duration. Arming was the one path that did not, so any other
     * ADB user finishing mid-arm could switch Wireless debugging off underneath it.
     */
    fun armLoopbackIfNeededWithReason(context: Context, mayProceed: () -> CallBlock? = { null }): LoopbackArm =
        asAdbUser(context, "arming the loopback listener") {
            armLoopbackLocked(context, mayProceed)
        }

    /**
     * [mayProceed] is asked last, inside [heavyAdbLock] and the lease, right before `tcpip:` restarts adbd (N2-011): only the Settings
     * toggle passes one. The recorder launcher re-arms with the default and is never refused, because a call that needs the recorder is
     * exactly when it does.
     */
    private fun armLoopbackLocked(context: Context, mayProceed: () -> CallBlock?): LoopbackArm = heavyAdbLock.withLockBlocking("arming the loopback listener") {
        if (connectLoopback(context)) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.LOOPBACK_ALREADY_ARMED))
            return@withLockBlocking LoopbackArm.ARMED
        }
        // Need a base connection to arm through — bootstrap via Wireless Debugging directly (NOT
        // ensureConnected, which in offline mode is loopback-only and would just fail here). This is the
        // one deliberate, transient WD use in offline mode; applyWdPolicy turns WD back off once armed.
        val base = connectViaWirelessDebuggingWithReason(context)
        if (base != BaseConnect.CONNECTED) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.CANNOT_ARM, Arg.code(base)))
            return@withLockBlocking when (base) {
                BaseConnect.NEEDS_WIRELESS_DEBUGGING -> LoopbackArm.NEEDS_WIRELESS_DEBUGGING
                BaseConnect.NO_WIFI -> LoopbackArm.NO_WIFI
                BaseConnect.WIRELESS_DEBUGGING_REFUSED -> LoopbackArm.WIRELESS_DEBUGGING_REFUSED
                else -> LoopbackArm.NO_ADB_SERVICE
            }
        }
        // ensureConnected may itself have landed us on loopback already (nothing left to arm).
        if (connectLoopback(context)) return@withLockBlocking LoopbackArm.ARMED

        // W3-G05 §6, round 2 (rv-g05b-r1 L1): the last moment before the adbd restart. Reaching Wireless debugging above can take
        // seconds, and a switch to Shizuku writes the mode under its own lock, not this one: re-read it here. Not a readable
        // built-in mode → no arm (arming restarts adbd, which stops Shizuku). The user's own button is not vetoed: its toggle is
        // only offered in built-in mode, and its outcome is what the screen shows.
        if (userRequest.get() != true) {
            val mode = com.baba.callvault.server.savedMode(context)
            if (mode == null || mode.needsShizuku) {
                val modeWord = mode?.let { Arg.code(it) } ?: AdbWords.word(AdbLines.WORD_UNREADABLE)
                TransportTimeline.event(context, SafeLine.of(AdbLines.AR_NOT_ARMED, modeWord))
                return@withLockBlocking LoopbackArm.NO_ADB_SERVICE
            }
        }

        // N2-011: the last look, after every wait above (Wireless debugging, the connection): a call that began meanwhile keeps its recorder.
        armBehindVeto(context, mayProceed) {
            val port = AppPreferences(context).getLoopbackAdbPort()
            val mgr = AdbConnectionManager.getInstance(context)
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.ARMING_TCPIP, Arg.port(port)))
            // The restart below kills any Shizuku server on the phone (measured on the OP9: adbd 7921 → 15968,
            // Shizuku gone and never restarted). It still goes ahead — a missed call cannot be recovered and a
            // Shizuku server can be started again — but the user is told which of their apps it cost. The
            // dialog that turns off-Wi-Fi recording on warns first, and marks itself with [asUserRequest].
            // The origin of a running Shizuku server is read inside `around`, BEFORE the restart; the same veto is asked again right
            // after that read (it can take a moment), so a call that began meanwhile still keeps its recorder (N2-044, audit #15).
            val vetoedAfterRead = AdbdChurnNotice.around(
                context, "arming off-Wi-Fi recording", underDialog = userRequest.get() == true,
                recheck = mayProceed, onVetoed = { it },
            ) {
                // Fire the tcpip: arm WITHOUT blocking. adbd restarts on receiving the OPEN and kills this very
                // connection, so reading the stream's response can stall forever (the read never gets an EOF when
                // the socket dies mid-flight). Opening the stream is what arms adbd; do it on a daemon thread with
                // a hard cap so a stalled open/close can never hang the caller.
                markOwnAdbdRestart()
                armFireThread(mgr, port)

                Thread.sleep(TCPIP_RESTART_WAIT_MS)
                runCatching { mgr.disconnect() }.onFailure { SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.POST_ARM_DISCONNECT_IGNORED, Arg.failure(it))) }
                Thread.sleep(POST_DISCONNECT_WAIT_MS)
                null
            }
            if (vetoedAfterRead != null) return@armBehindVeto armVetoed(context, vetoedAfterRead)

            // Wait for the listener rather than taking one look at it. adbd needs longer to come back on a
            // phone that is still booting than on an idle one, and a single refused attempt used to write the
            // whole round off -- which sent the next round through a 12 s mDNS timeout and borrowed Wireless
            // debugging all over again. Measured on the OP12: three wasted rounds, 73 s, five or six visible
            // Wireless-debugging cycles. See [LoopbackArmWait].
            val startedAt = SystemClock.elapsedRealtime()
            val armed = LoopbackArmWait.awaitListener(
                budgetMs = LOOPBACK_SELFHEAL_MS,
                graceMs = LOOPBACK_ARM_GRACE_MS,
                intervalMs = LOOPBACK_RETRY_INTERVAL_MS,
                now = { SystemClock.elapsedRealtime() },
                sleep = { Thread.sleep(it) },
                isArmed = { isLoopbackArmed(context) },
                connect = { connectLoopback(context) },
            )
            val waitedMs = SystemClock.elapsedRealtime() - startedAt
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.ARM_RESULT, Arg.port(port), Arg.flag(armed), Arg.ms(waitedMs)))
            if (armed) LoopbackArm.ARMED else LoopbackArm.PORT_DID_NOT_COME_UP
        }
    }

    /**
     * The in-lock veto of the arm (N2-011), a seam so the race is tested: [mayProceed] is asked first, and a refusal (or a throw, read as
     * [CallBlock.UNREADABLE]) returns the busy answer WITHOUT running [arm], the part that sends `tcpip:` and restarts adbd.
     */
    internal inline fun armBehindVeto(context: Context, mayProceed: () -> CallBlock?, arm: () -> LoopbackArm): LoopbackArm {
        val why = askVeto(mayProceed)
        if (why == null) return arm()
        return armVetoed(context, why)
    }

    /** The told refusal of an arm: said, on the timeline, and the busy answer (also used when the veto is asked again after the origin read). */
    internal fun armVetoed(context: Context, why: CallBlock): LoopbackArm {
        val whyArg = Arg.line(SafeLine.of(why.word))
        SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.ARM_NOT_ARMING_BUSY, whyArg))
        runCatching { TransportTimeline.event(context, SafeLine.of(AdbLines.AR_NOT_ARMED_BUSY, whyArg)) }
        return why.toBusyArm()
    }

    /** The in-lock veto of the close (audit #15), a seam like [armBehindVeto]: a refusal returns false and [close] (`usb:`) never runs. */
    internal inline fun closeBehindVeto(context: Context, mayProceed: () -> CallBlock?, close: () -> Boolean): Boolean {
        val why = askVeto(mayProceed)
        if (why == null) return close()
        return closeVetoed(context, why)
    }

    /** The told refusal of a close (also used when the veto is asked again after the origin read): false, said, on the timeline. */
    internal fun closeVetoed(context: Context, why: CallBlock): Boolean {
        val whyArg = Arg.line(SafeLine.of(why.word))
        SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DISARM_NOT_CLOSING, whyArg))
        runCatching { TransportTimeline.event(context, SafeLine.of(AdbLines.AR_NOT_CLOSED, whyArg)) }
        return false
    }

    /** A veto that throws is an unreadable state, and an unreadable state never allows an adbd restart. */
    internal inline fun askVeto(mayProceed: () -> CallBlock?): CallBlock? =
        try { mayProceed() } catch (e: Exception) { CallBlock.UNREADABLE }

    /**
     * Opens `tcpip:<port>` to arm adbd, on a bounded daemon thread. The open triggers adbd's restart;
     * we neither read the response (the connection dies mid-read) nor wait beyond [ARM_FIRE_CAP_MS]
     * (a stalled open must not hang arming). Any leftover thread is a daemon and self-reaps.
     */
    private fun armFireThread(mgr: AdbConnectionManager, port: Int) = fireStream(mgr, "tcpip:$port", "cv-arm-tcpip")

    /** Opens [service] (`tcpip:<port>` or `usb:`) on a bounded daemon thread, as [armFireThread] always did; the pairing refresh fires `usb:` the same way. */
    private fun fireStream(mgr: AdbConnectionManager, service: String, threadName: String) {
        val t = Thread {
            runCatching { mgr.openStream(service).close() }
                .onFailure { SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.ARM_OPEN_ENDED, Arg.failure(it))) }
        }.apply { isDaemon = true; name = threadName }
        t.start()
        t.join(ARM_FIRE_CAP_MS)
        if (t.isAlive) SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.ARM_OPEN_TIMEOUT, Arg.ms(ARM_FIRE_CAP_MS)))
    }

    /**
     * Closes the classic-tcpip listener (reverting adbd to USB mode via the `usb:` service — the device
     * side of `adb usb`), so the open port doesn't linger until reboot after the user turns OFF offline
     * recording. Best-effort + bounded (adbd restarts on the request, so it can stall); if it can't run
     * now, the port simply closes on the next reboot. Call OFF the main thread.
     */
    fun disarmLoopback(context: Context, mayProceed: () -> CallBlock? = { null }): Boolean = heavyAdbLock.withLockBlocking("closing the loopback listener") {
        // A listener another app armed (a Shizuku fork's TCP mode) is not ours to close: closing it restarts
        // adbd, stops that app, and takes away what it set up.
        // Read the port itself: offline mode is already off by now, so isLoopbackArmed would not see it.
        if (LoopbackPorts.isListening(adbdTcpPort()) && !isOwnLoopbackArmed(context)) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DISARM_OTHER_APP))
            return@withLockBlocking true
        }
        // Nothing is listening: `usb:` would restart adbd for no reason, and that stops a running Shizuku (C35).
        if (!LoopbackPorts.isListening(adbdTcpPort())) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DISARM_NO_LISTENER))
            return@withLockBlocking true
        }
        val mgr = AdbConnectionManager.getInstance(context)
        if (!mgr.isConnected && !ensureConnected(context)) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DISARM_NO_CONNECTION))
            return@withLockBlocking false
        }
        // Asked last, inside the heavy-operation lock and the caller's lease, right before `usb:` restarts adbd: a call that began
        // while this waited for the connection must not lose its recorder (audit #15).
        closeBehindVeto(context, mayProceed) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DISARMING))
            // Closing the listener restarts adbd exactly as opening it did, so it stops a running Shizuku the
            // same way. Turning off-Wi-Fi recording OFF has no warning dialog, so this one is always told after.
            val vetoedAfterRead = AdbdChurnNotice.around(
                context, "closing the off-Wi-Fi listener", recheck = mayProceed, onVetoed = { it },
            ) {
                markOwnAdbdRestart()
                val t = Thread {
                    runCatching { mgr.openStream("usb:").close() }
                        .onFailure { SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.USB_REVERT_ENDED, Arg.failure(it))) }
                }.apply { isDaemon = true; name = "cv-disarm-tcpip" }
                t.start()
                t.join(ARM_FIRE_CAP_MS)
                Thread.sleep(TCPIP_RESTART_WAIT_MS)
                runCatching { mgr.disconnect() }.onFailure { SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.POST_DISARM_DISCONNECT_IGNORED, Arg.failure(it))) }
                null
            }
            if (vetoedAfterRead != null) return@closeBehindVeto closeVetoed(context, vetoedAfterRead)
            true
        }
    }

    // ---- Pairing refresh (BabApps #496, design E2 §1.5, round 3): the hop's two adbd restarts and its connect, each its own bounded entry ----

    /**
     * `tcpip:` and nothing else, on the connection that exists: no connect, no re-arm, no `ensureConnected` under the lock (never
     * [armLoopbackLocked], whose blocking wait ignores a stop). Waits for [heavyAdbLock] only while [stop] says to; a stop returns [FireResult.BUSY]
     * with nothing sent. Wrapped in [AdbdChurnNotice.around] like every adbd restart we cause.
     */
    internal fun pairingFireTcpip(context: Context, stop: () -> Boolean): FireResult =
        heavyAdbLock.withLockWaiting("opening the pairing refresh listener", stop, onBusy = { FireResult.BUSY }) {
            val mgr = AdbConnectionManager.getInstance(context)
            if (!mgr.isConnected) {
                FireResult.NOT_SENT
            } else {
                val port = AppPreferences(context).getLoopbackAdbPort()
                // The call veto is asked once more after the Shizuku origin read (G13-D2's `around`): a ring that came meanwhile sends nothing.
                AdbdChurnNotice.around(
                    context, "refreshing the pairing",
                    recheck = { if (stop()) CallBlock.CALL_UP else null }, onVetoed = { FireResult.BUSY },
                ) {
                    markOwnAdbdRestart()
                    fireStream(mgr, "tcpip:$port", "cv-arm-tcpip")
                    FireResult.FIRED
                }
            }
        }

    /** One bounded loopback connect (a classic key-authenticated one), never queueing for the connect lock. */
    internal fun pairingConnectLoopbackOnce(context: Context): Boolean =
        connectLock.withLockIfFree(onBusy = { false }) { connectLoopbackWithin(context, PAIRING_LOOPBACK_BUDGET_MS) }

    /** True when adbd already listens on a tcp port (any: the user's, another app's, an earlier hop's); the property is read, nothing is sent. */
    internal fun pairingForeignTcpListener(): Boolean = LoopbackPorts.isListening(adbdTcpPort())

    /**
     * `usb:` on the connection that exists, only when the listening port is ours (another app's listener is left alone), with the same stop as the
     * fire. The port property is read first: nothing listening needs no restart, and clears the marker.
     */
    internal fun pairingCloseUsb(context: Context, stop: () -> Boolean): CloseResult =
        heavyAdbLock.withLockWaiting("closing the pairing refresh listener", stop, onBusy = { CloseResult.BUSY }) {
            val mgr = AdbConnectionManager.getInstance(context)
            when {
                !LoopbackPorts.isListening(adbdTcpPort()) -> CloseResult.NO_LISTENER
                !isOwnLoopbackArmed(context) -> CloseResult.NOT_OURS
                // No connection (the hop's own died with adbd's restart, or the process is new): a fresh one over loopback, which works on any
                // network, so a close never waits for a Wi-Fi (round 2, security HIGH). Never queueing for the connect lock.
                !mgr.isConnected && !connectLock.withLockIfFree(onBusy = { false }) { connectLoopbackWithin(context, PAIRING_LOOPBACK_BUDGET_MS) } -> CloseResult.FAILED
                else -> {
                    AdbdChurnNotice.around(
                        context, "closing the pairing refresh listener",
                        recheck = { if (stop()) CallBlock.CALL_UP else null }, onVetoed = { CloseResult.BUSY },
                    ) {
                        markOwnAdbdRestart()
                        fireStream(mgr, "usb:", "cv-disarm-tcpip")
                        CloseResult.CLOSED
                    }
                }
            }
        }

    /** The alarm trigger's first step: Wireless debugging on through the enable gate (the caller lifts the idle block), then a short connect over it. */
    internal fun pairingEnableAndConnect(context: Context, isCancelled: () -> Boolean): Boolean {
        if (!enableWirelessDebugging(context)) return false
        return connectLock.withLockIfFree(onBusy = { false }) {
            val mgr = AdbConnectionManager.getInstance(context)
            mgr.isConnected || connectWithoutEnabling(context, mgr, PAIRING_CONNECT_BUDGET_MS, isCancelled)
        }
    }

    /** Whether the enable gate would refuse a Wireless-debugging write (read only; the caller lifts the idle block the mode itself puts there). */
    internal fun pairingGateRefuses(context: Context): Boolean =
        when (enableGateRead(context, AppPreferences(context), borrowing = false).verdict) {
            WirelessDebuggingEnable.WRITE, WirelessDebuggingEnable.ALREADY_ON -> false
            else -> true
        }


    // ---- Wireless-debugging helpers ----

    /** Returns true if the app currently holds WRITE_SECURE_SETTINGS. */
    fun hasWriteSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Reads the adb_wifi_enabled global setting (Wireless debugging). */
    fun isWirelessDebuggingEnabled(context: Context): Boolean =
        // The debug fault redacts this read as Android 17 QPR3 does; decisions use [WirelessDebuggingReading.state].
        !AdbSettingsFault.isInjected(context) && WirelessDebuggingReading.rawApp(context) == 1

    /**
     * Turns Wireless debugging on by writing adb_wifi_enabled=1. Requires WRITE_SECURE_SETTINGS.
     * Returns true if the write succeeded (or it was already on).
     */
    fun enableWirelessDebugging(context: Context): Boolean {
        // A path that exists only because the user turned the switch off (the keep-alive's open-port relaunch)
        // must not enable it even when the "override my Wireless-debugging-off" setting is on.
        if (!wirelessDebuggingEnableAllowed()) {
            lastEnableGate = SafeLine.of(AdbLines.EG_NOT_ALLOWED)
            decision(context, "enable", "NOT_ALLOWED", SafeLine.of(AdbLines.EG_NOT_ALLOWED_DECISION))
            return false
        }
        // Samsung Auto Blocker turns the switch off again at once (BabApps #418): writing only restarts the fight and wakes adbd's
        // AdbService for nothing. Said in the always-on timeline, once per state; resumes by itself when the verdict clears.
        if (AutoBlocker.isBlocking(context)) {
            lastEnableGate = SafeLine.of(AdbLines.EG_AUTO_BLOCKER)
            trace(context, "enable-auto-blocker", SafeLine.of(AdbLines.EG_AUTO_BLOCKER_TRACE, Arg.line(AutoBlocker.reportSafeLine(context))), always = true)
            return false
        }
        val prefs = AppPreferences(context)
        // A borrow is a loan, not a transfer: the switch goes back in `releaseWirelessDebugging` and the
        // user's preference below is deliberately left standing, so the next boot borrows again rather
        // than deciding the switch is now ours. See [LoopbackBorrowPolicy].
        val borrowing = mayBorrowWirelessDebugging(context)
        val gate = enableGateRead(context, prefs, borrowing)
        val verdict = gate.verdict
        lastEnableGate = SafeLine.of(AdbLines.EG_VERDICT, Arg.code(verdict))
        // Always on, once per change of decision+inputs (BabApps #419): why the switch was or was not written, with debug logging off.
        val decisionText: SafeLine = SafeLine.of(AdbLines.EG_DECISION, Arg.code(verdict), Arg.line(gate.line))
        when (verdict) {
            // Already on means it is the user's, not ours — recorded so nothing later mistakes it for a
            // switch we are entitled to undo (#30).
            WirelessDebuggingEnable.ALREADY_ON -> {
                decision(context, "enable", "$verdict|${gate.line}", decisionText)
                return true
            }
            WirelessDebuggingEnable.NO_GRANT -> {
                decision(context, "enable", "$verdict|${gate.line}", decisionText)
                return false
            }
            // The framework would put it straight back to 0, and on OxygenOS/One UI the attempt also
            // turned the user's USB debugging on and restarted adbd (#24, #39). See the gate.
            // The user switched it off and has not opted into CallVault overriding that. The notification
            // says recording is paused and offers to turn it back on.
            WirelessDebuggingEnable.RESPECT_USER -> {
                decision(context, "enable", "$verdict|${gate.line}", SafeLine.of(AdbLines.EG_DECISION_RESPECT_USER, Arg.line(decisionText)))
                return false
            }
            WirelessDebuggingEnable.NO_WIFI -> {
                decision(context, "enable", "$verdict|${gate.line}", SafeLine.of(AdbLines.EG_DECISION_NO_WIFI, Arg.line(decisionText)))
                return false
            }
            // G04-E: the mode keeps it off between calls; no call, ring or probe asked for this write.
            WirelessDebuggingEnable.DURING_CALLS_IDLE -> {
                decision(context, "enable", "$verdict|${gate.line}", SafeLine.of(AdbLines.EG_DECISION_DURING_CALLS_IDLE, Arg.line(decisionText)))
                return false
            }
            WirelessDebuggingEnable.WRITE -> Unit
        }
        if (borrowing) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.BORROWING_WD))
        }
        markOwnWirelessDebuggingWrite(1)
        // Approved through the recorder, Android switches it on without asking about the network. Otherwise
        // the plain write, which on an untrusted network shows Android's prompt.
        val approvedViaRecorder = approveNetworkViaRecorder(context, prefs, WirelessDebuggingEnable.WRITE)
        val write = if (approvedViaRecorder) null else writeWirelessDebuggingOn(context)
        // Already on by a trusted read (BabApps #411): the state is as wanted, so this is a success for the caller (no "failed", no
        // retry), but nothing was written and nothing is claimed: the mark made above is dropped, or a user off arriving next
        // would read as ours and be switched on against the user.
        val alreadyOn = write?.alreadySet == true
        if (alreadyOn) unmarkOwnWirelessDebuggingWrite(1)
        val enabled = approvedViaRecorder || write?.written == true || alreadyOn
        decision(
            context, "enable", "$verdict|${gate.line}|$enabled|$alreadyOn",
            SafeLine.of(
                AdbLines.EG_DECISION_WRITE, Arg.line(decisionText), Arg.flag(enabled),
                AdbWords.word(if (alreadyOn) AdbLines.EG_ALREADY_ON else AdbLines.WORD_EMPTY),
                AdbWords.word(if (borrowing) AdbLines.EG_BORROWED else AdbLines.WORD_EMPTY),
            ),
        )
        if (enabled && userRequest.get() == true) {
            WirelessDebuggingRefusalLatch.shared.clear() // the user asked (in-app button): a remembered refusal no longer stands
            // A button that needs the switch (Pair in setup, off-Wi-Fi recording) is consent for CallVault to MANAGE it, not "keep it on": the owner is ours
            // (recordOurEnable) and the wish is left as it was. WANTS_ON comes only from an explicit answer ("Turn it back on") or the user's own ON.
        }
        if (enabled && !alreadyOn) recordOurEnable(context, prefs, borrowing) else if (!enabled) lastEnableGate = SafeLine.of(AdbLines.EG_WRITE_FAILED)
        return enabled
    }

    /**
     * The plain write of `adb_wifi_enabled = 1`, through [AdbSettingsWriter]: the live recorder first, the app's own ADB
     * shell, and only then the app's own write, which Android 17 QPR3 Beta 3+ refuses (BabApps #407). When nothing can
     * write, the user is asked to switch it on and is one tap from the row.
     */
    private fun writeWirelessDebuggingOn(context: Context): SettingWriteResult {
        if (AutoBlocker.isBlocking(context)) return SettingWriteResult(WriteOutcome.FAILED, null, "Samsung Auto Blocker is blocking; nothing written")
        // G04-E (#124): "only during calls" exists to switch this on at the ring, so the call veto must not refuse this one write (design §7.2 step 2:
        // the arming itself, no recorder to protect). Narrow: this ON write only, only while the mode's window is open, asked again before each write.
        val result = if (DuringCallsWd.armWriteMayPassCallVeto(context)) {
            AdbSettingsWriter.liftingCallVeto({ DuringCallsWd.armWriteMayPassCallVeto(context) }, why = AdbSettingsWriter.LiftWhy.DURING_CALLS_ARM_AT_RING) {
                AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1")
            }
        } else {
            AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1")
        }
        if (!result.written && !result.alreadySet) {
            SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.WD_ON_FAILED, Arg.code(result.outcome), AdbWords.trail(result.trail)))
            if (result.outcome == WriteOutcome.BLOCKED) askUserAfterBlockedEnable(context)
        }
        return result
    }

    /** "Turn it on" only when the shell read says it is off; "check it" when nothing could read it; nothing when it is on. */
    private fun askUserAfterBlockedEnable(context: Context) {
        when (WirelessDebuggingReading.state(context)) {
            WdState.OFF -> AdbWriteBlockNotice.askToSwitchOn(context, WdAsk.SWITCH_ON)
            WdState.UNKNOWN, WdState.NO_INFO -> AdbWriteBlockNotice.askToSwitchOn(context, WdAsk.CHECK)
            WdState.ON -> SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.WD_READS_ON_SHELL))
        }
    }

    /** The gate's verdict and the inputs it was given, as words for the always-on line (booleans and enum names only, no network name). */
    private class GateRead(val verdict: WirelessDebuggingEnable, val line: SafeLine)

    private fun enableGate(context: Context, prefs: AppPreferences, borrowing: Boolean): WirelessDebuggingEnable =
        enableGateRead(context, prefs, borrowing).verdict

    private fun enableGateRead(context: Context, prefs: AppPreferences, borrowing: Boolean): GateRead {
        // The shell's read where the app's is redacted (BabApps #407): an "off" that is only a hidden read is not an off.
        val alreadyOn = WirelessDebuggingReading.state(context) == WdState.ON
        val hasGrant = hasWriteSecureSettings(context)
        val wifi = WifiState.of(context)
        // Where the read can be redacted, an off nothing proves was Android's or ours is treated as the user's.
        // WAITING (a crash reboot whose off cannot yet be explained) is a hold on every phone shape, redacted or not.
        val userTurnedOff = prefs.wasWirelessDebuggingTurnedOffByUser() || userOffPending.isPending() || WdWaiting.isWaiting(context) ||
            (!WirelessDebuggingReading.userStateProven(context) && ownCycle.get() != true)
        val enforced = prefs.isWirelessDebuggingEnforced()
        val userRequested = userRequest.get() == true
        val verdict = WirelessDebuggingEnableGate.decide(
            alreadyOn = alreadyOn,
            hasGrant = hasGrant,
            wifi = wifi,
            userTurnedOff = userTurnedOff,
            enforced = enforced,
            userRequested = userRequested,
            borrowingForLoopback = borrowing,
            duringCallsIdle = DuringCallsWd.idleBlocksEnable(context),
        )
        val inputs = SafeLine.of(
            AdbLines.EG_INPUTS, Arg.flag(alreadyOn), Arg.flag(hasGrant), Arg.code(wifi), Arg.flag(userTurnedOff), Arg.flag(enforced), Arg.flag(userRequested), Arg.flag(borrowing),
        )
        return GateRead(verdict, inputs)
    }

    internal fun recordOurEnable(context: Context, prefs: AppPreferences, borrowing: Boolean) {
        // Only reached by an ON that was really written (not ALREADY_SET): a new Wireless-debugging session, a new adbd port.
        ConnectPortFinder.onWirelessDebuggingChanged()
        // A join toggle that was cut short with the switch not ours before it: the switch stays the user's (#30).
        if (!JoinToggleMarker(context).treatsSwitchAsUsers()) prefs.setWirelessDebuggingEnabledByUs(true)
        // Only a write that is ours to keep clears the user's choice. Clearing it on a borrow would
        // quietly convert "the user turned this off" into "CallVault owns this switch" after one
        // reboot, which is the opposite of what borrowing is for.
        if (!borrowing) prefs.setWirelessDebuggingTurnedOffByUser(false)
    }

    /**
     * Approves the Wi-Fi the phone has just joined, while the recorder is still alive to do it (opt-in).
     *
     * Android switches Wireless debugging off when Wi-Fi changes. Today it comes back on only when the
     * recorder next has to be restarted, and by then there is no shell-uid process left to approve the
     * network, so Android asks. Approving now, with the recorder running, means the restart finds Wireless
     * debugging already on. Never falls back to the plain write: that would only bring the prompt forward.
     * Blocking; call off the main thread.
     */
    fun approveCurrentNetworkIfWanted(context: Context): Boolean {
        lastWifiApproveSkip = null
        val prefs = AppPreferences(context)
        if (!prefs.isWifiNetworkAutoApproveEnabled()) return false
        val borrowing = mayBorrowWirelessDebugging(context)
        val gate = enableGate(context, prefs, borrowing)
        if (gate != WirelessDebuggingEnable.WRITE) {
            lastWifiApproveSkip = gate
            SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.WIFI_NOT_APPROVING, Arg.code(gate)))
            decision(context, "wifi-approve", "skip:$gate", SafeLine.of(AdbLines.EG_WIFI_SKIP, Arg.code(gate)))
            return false
        }
        decision(context, "wifi-approve", "enable", SafeLine.of(AdbLines.EG_WIFI_ENABLE, Arg.code(gate), Arg.flag(borrowing)))
        markOwnWirelessDebuggingWrite(1)
        return settleNetworkApproval(
            approved = approveNetworkViaRecorder(context, prefs, gate),
            recordOurs = {
                recordOurEnable(context, prefs, borrowing)
                WirelessDebuggingRefusalLatch.shared.clear() // "Always allow on this network": the refusal that was remembered is answered
            },
            release = { releaseWirelessDebugging(context, "network approved") },
            onFailed = { decision(context, "wifi-approve", "failed", SafeLine.of(AdbLines.EG_WIFI_FAILED)) },
        )
    }

    /**
     * What follows the recorder's attempt to approve the network. A failed approval says so and changes nothing. A successful one records
     * our write, then ends in the ordinary release (N2-114): the approval left Wireless debugging on at every join, for USB-debugging
     * users too, and with the recorder alive nothing needs it. The same release as after a launch decides, so the ownership rule, the
     * "never turn it off" setting and adbd's last transport are all kept, and a switch that is not ours is left alone.
     */
    internal fun settleNetworkApproval(approved: Boolean, recordOurs: () -> Unit, release: () -> Unit, onFailed: () -> Unit): Boolean {
        if (!approved) {
            onFailed()
            return false
        }
        recordOurs()
        release()
        return true
    }

    /** How [toggleWirelessDebuggingForJoin] ended. */
    enum class JoinToggle {
        /** Written 0 then 1, and it does not read 0 afterwards (it reads 1, or Android hides it from apps). */
        ON_AFTER_TOGGLE,

        /** Written 0 then 1, but Android put it back to an explicit 0: it will not run Wireless debugging on this network (prompt or no trust). */
        ANDROID_PUT_IT_BACK_OFF,

        /** A write was refused or threw. If the 0 was written but the 1 could not be, the marker stays and [recoverInterruptedJoinToggle] puts it back. */
        WRITE_FAILED,

        /** Another revival or toggle holds the lock: nothing was written. */
        BUSY,

        /** The caller's last look before writing said no (a call began, the service stopped, the user switched it off): nothing was written. */
        VETOED_AT_WRITE,
    }

    /**
     * Switches Wireless debugging off and on once, so Android looks at the Wi-Fi the phone has just joined again
     * (BabApps item 143). The caller has already decided it may ([WifiJoinRecoveryPolicy]). Both writes are marked as
     * ours so the switch observer does not take them for the user's, but only when the write was accepted. Blocking
     * (about [JOIN_TOGGLE_OFF_MS] + [JOIN_TOGGLE_READBACK_MS]); call off the main thread.
     *
     * Safety (review H2): a [JoinToggleMarker] with the prior ownership is committed BEFORE the 0 is written and cleared
     * only after the switch is on again and ownership is put back exactly (as the revival cycle does). A process that dies
     * in between is repaired by [recoverInterruptedJoinToggle] at the next start.
     *
     * Locking: [reviveLock] is held only for the marker, the 0, the wait and the app's own 1 (about 1 s, under the 2 s entry
     * wait of a call-start revival). The 0 is the app's own write and was accepted, so the app's own 1 is proven to work and
     * is tried first; only when it is refused do the recorder and the app's ADB shell try, OUTSIDE the lock, under one total
     * deadline ([JOIN_TOGGLE_FALLBACK_MS]), after looking again inside the lock that the marker is still pending.
     * A call does not veto the app's own 1 ([WritePlan.RESTORE_OWN_OFF]): a call must not keep the user's switch off. If even
     * that is refused during a call, the marker is renewed and the recovery finishes after the call.
     * [mayWriteNow] is asked right before the 0; [callUp] is polled during the off wait and cuts it short, because the
     * 1 is always written.
     */
    fun toggleWirelessDebuggingForJoin(
        context: Context,
        mayWriteNow: () -> Boolean,
        callUp: () -> Boolean = { false },
        trustKey: String? = null, // BabApps #554: the network the toggle trusts, kept in the marker for a crash recovery
        betweenOffAndOn: (() -> Unit)? = null, // BabApps #554 R8: replaces the fixed wait; the 1 is written whatever it does
    ): JoinToggle {
        val prefs = AppPreferences(context)
        val marker = JoinToggleMarker(context)
        var busy = true
        var needsFallback = false
        val written = reviveLock.withLockIfFree(onBusy = { null }) {
            busy = false
            if (!mayWriteNow()) return@withLockIfFree JoinToggle.VETOED_AT_WRITE
            if (!marker.begin(prefs.wasWirelessDebuggingEnabledByUs(), trustKey = trustKey)) {
                timeline(context, SafeLine.of(AdbLines.JT_MARKER_FAIL))
                return@withLockIfFree JoinToggle.WRITE_FAILED
            }
            if (!joinToggleOffWrite(context)) {
                marker.clear()
                return@withLockIfFree JoinToggle.WRITE_FAILED
            }
            // From here the switch is off by our hand: the 1 is written whatever happens to the wait in between.
            if (betweenOffAndOn != null) {
                runCatching(betweenOffAndOn).onFailure { timeline(context, SafeLine.of(AdbLines.JT_HOOK_FAILED, Arg.failure(it))) }
            } else try {
                var waited = 0L
                while (waited < JOIN_TOGGLE_OFF_MS && !callUp()) {
                    Thread.sleep(JOIN_TOGGLE_STEP_MS)
                    waited += JOIN_TOGGLE_STEP_MS
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (waitingForWifi(context)) { // Wi-Fi can drop during the wait
                renewMarker(context, marker)
                timeline(context, SafeLine.of(AdbLines.JT_NO_WIFI))
                return@withLockIfFree JoinToggle.WRITE_FAILED
            }
            val first = restoreOnAppFirst(context, marker)
            if (first == null) { // the user switched it off meanwhile: not ours to undo
                finishRestored(context, prefs, marker)
                timeline(context, SafeLine.of(AdbLines.JT_USER_OFF))
                return@withLockIfFree JoinToggle.WRITE_FAILED
            }
            if (!first.written && !first.alreadySet) {
                needsFallback = true
                return@withLockIfFree JoinToggle.WRITE_FAILED // marker stays until the fallback or the recovery puts it back
            }
            finishRestored(context, prefs, marker)
            null
        }
        if (busy) return JoinToggle.BUSY
        if (needsFallback) {
            if (restoreOnFallback(context, marker) != RestoreEnd.ON) {
                timeline(context, SafeLine.of(AdbLines.JT_FALLBACK_NOT_ON))
                return JoinToggle.WRITE_FAILED
            }
        } else if (written != null) {
            return written
        }
        Thread.sleep(JOIN_TOGGLE_READBACK_MS)
        // The shell's read where the app's own is redacted (Android 17 QPR3): a hidden 0 is not Android putting it back off.
        val readBack = when (WirelessDebuggingReading.state(context)) {
            WdState.OFF -> 0
            WdState.ON -> 1
            WdState.UNKNOWN, WdState.NO_INFO -> null
        }
        val outcome = if (WirelessDebuggingRefusal.isRefusal(readBack)) JoinToggle.ANDROID_PUT_IT_BACK_OFF else JoinToggle.ON_AFTER_TOGGLE
        timeline(context, SafeLine.of(AdbLines.JT_ENDED, Arg.code(outcome)))
        return outcome
    }

    /**
     * The toggle's off half: the app's own write only, as the revival cycle's ([cycleOffWrite]). A shell connection dies with
     * adbd, so an off made that way could not be followed by the on; on a build that refuses the app's own write the toggle
     * is not started at all and nothing is changed (the 143 nudge is best effort; the switch is never left off for it).
     * Marked pending before the write and confirmed only once it was written.
     */
    private fun joinToggleOffWrite(context: Context): Boolean {
        if (AutoBlocker.isBlocking(context)) {
            timeline(context, SafeLine.of(AdbLines.JT_AB_NOT_STARTED))
            return false
        }
        markOwnWirelessDebuggingWritePending(0)
        val result = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0", WritePlan.APP_ONLY)
        if (result.written) {
            confirmOwnWirelessDebuggingWrite(0)
            return true
        }
        unmarkOwnWirelessDebuggingWrite(0)
        timeline(context, SafeLine.of(AdbLines.JT_WRITE0_FAILED, Arg.code(result.outcome), AdbWords.trail(result.trail)))
        return false
    }

    /**
     * True while there is positively no Wi-Fi: the normal enable's own rule ([WirelessDebuggingEnableGate], NO_WIFI) is reused, so
     * a restore never writes where the enable would not (on OxygenOS 16 and One UI 7 such a write restarted adbd and killed Shizuku).
     * A restore waiting for Wi-Fi renews its marker like a call wait and goes on at the next tick or Wi-Fi join.
     */
    private fun waitingForWifi(context: Context): Boolean = WirelessDebuggingEnableGate.decide(
        alreadyOn = false, hasGrant = true, wifi = WifiState.of(context),
    ) == WirelessDebuggingEnable.NO_WIFI

    /** True when the user has switched it off (a flag, or a verdict still settling): not ours to switch on again. */
    private fun userSwitchedItOff(context: Context): Boolean =
        AppPreferences(context).wasWirelessDebuggingTurnedOffByUser() || userOffPending.isPending() || WdWaiting.isWaiting(context)

    /**
     * What the switch reads a moment after a restore write: the success line comes from this, not from the write's answer
     * (Android can put it straight back). Off the lock: it waits and may ask the shell. No new write follows an OFF.
     */
    private fun restoreReadBackNote(context: Context, onAndroidRefused: () -> Unit = {}): SafeLine {
        try { Thread.sleep(RESTORE_READBACK_MS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        return when (WirelessDebuggingReading.state(context)) {
            WdState.ON -> SafeLine.of(KeepAliveLines.JT_READ_ON)
            // Same typed refusal as the toggle's ANDROID_PUT_IT_BACK_OFF: the caller arms the latch so the next relaunch does not re-prompt (#420).
            WdState.OFF -> onAndroidRefused().let { SafeLine.of(KeepAliveLines.JT_READ_OFF) }
            WdState.UNKNOWN, WdState.NO_INFO -> SafeLine.of(KeepAliveLines.JT_READ_UNKNOWN)
        }
    }

    /** The revival lock, for tests that need another thread to hold it. */
    internal fun reviveLockForTest(): BoundedEntryLock = reviveLock

    /** How a restore ended: on again, left off because the user switched it off, or not done (the marker stays). */
    internal enum class RestoreEnd { ON, USER_OFF, GAVE_UP }

    /**
     * The app's own 1, first: a call does not veto it while the toggle is in flight, no route that needs a connection.
     * Null when the user has switched it off since (read again right here): nothing is written. Call with [reviveLock] held.
     */
    private fun restoreOnAppFirst(context: Context, marker: JoinToggleMarker): SettingWriteResult? {
        if (userSwitchedItOff(context)) return null
        if (waitingForWifi(context)) return SettingWriteResult(WriteOutcome.FAILED, null, "no Wi-Fi")
        // A recovery outside the flight waits for a call: nothing will be written, so nothing is marked.
        if (!marker.inFlight(System.currentTimeMillis()) && isCallInProgress(context)) {
            return SettingWriteResult(WriteOutcome.REFUSED_CALL, null, "a call is in progress")
        }
        // Known to be refused: nothing will be written, so nothing is marked (no churn at every tick).
        if (AdbSettingsWriter.appWriteState(context) == AppWriteState.BLOCKED) {
            return SettingWriteResult(WriteOutcome.BLOCKED, null, "this build refuses the app's own write")
        }
        // Round 2 (M2): Auto Blocker answers any switch change by turning both off; the restore waits like a call wait (the marker stays).
        if (AutoBlocker.isBlocking(context)) {
            timeline(context, SafeLine.of(AdbLines.JT_RESTORE_WAITS))
            return SettingWriteResult(WriteOutcome.FAILED, null, "Samsung Auto Blocker is blocking")
        }
        markOwnWirelessDebuggingWritePending(1)
        val result = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1", WritePlan.RESTORE_OWN_OFF)
        if (result.written) confirmOwnWirelessDebuggingWrite(1) else unmarkOwnWirelessDebuggingWrite(1)
        if (!result.written && !result.alreadySet) SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.JOIN_WRITE_FAILED, Arg.code(result.outcome), AdbWords.trail(result.trail)))
        return result
    }

    /**
     * The 1 through the recorder and the app's ADB shell, for a build that refuses the app's own write. Runs WITHOUT
     * [reviveLock] (a recorder round trip can take seconds); the marker is looked at again inside the lock before each
     * attempt, and the result is put in place inside it. One total deadline over all tries. A call ends the attempt before
     * anything is marked (nothing will be written, so no churn) and renews the marker. True when the switch is on again.
     */
    internal fun restoreOnFallback(context: Context, marker: JoinToggleMarker): RestoreEnd {
        val deadline = android.os.SystemClock.elapsedRealtime() + JOIN_TOGGLE_FALLBACK_MS
        repeat(JOIN_TOGGLE_ON_TRIES) { attempt ->
            if (android.os.SystemClock.elapsedRealtime() >= deadline) return RestoreEnd.GAVE_UP
            val stillPending = reviveLock.withLockIfFree(onBusy = { null }) { marker.isPending() } ?: return RestoreEnd.GAVE_UP
            if (!stillPending) return RestoreEnd.ON // somebody else put it back and cleared the marker
            // Read again right before each write: the user may have switched it off while an earlier try was running.
            if (userSwitchedItOff(context)) {
                finishRestoredIfStillPending(context, marker)
                return RestoreEnd.USER_OFF
            }
            if (isCallInProgress(context) || waitingForWifi(context)) {
                renewMarker(context, marker)
                return RestoreEnd.GAVE_UP
            }
            if (AutoBlocker.isBlocking(context)) {
                timeline(context, SafeLine.of(AdbLines.JT_RESTORE_WAITS))
                renewMarker(context, marker)
                return RestoreEnd.GAVE_UP
            }
            markOwnWirelessDebuggingWritePending(1)
            val result = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "1")
            if (result.written || result.alreadySet) {
                // Already on: nothing was written, so there is no change event to attribute; the mark is dropped.
                if (result.written) confirmOwnWirelessDebuggingWrite(1) else unmarkOwnWirelessDebuggingWrite(1)
                // The toggle's own action is over now, even if the lock is busy: an off after this is the user's.
                marker.endFlight()
                finishRestoredIfStillPending(context, marker)
                return RestoreEnd.ON
            }
            unmarkOwnWirelessDebuggingWrite(1)
            timeline(context, SafeLine.of(AdbLines.JT_WRITE1_FAILED, Arg.seq(attempt + 1), Arg.code(result.outcome), AdbWords.trail(result.trail)))
            when (result.outcome) {
                WriteOutcome.BLOCKED -> { askUserAfterBlockedEnable(context); return RestoreEnd.GAVE_UP }
                WriteOutcome.REFUSED_CALL -> { renewMarker(context, marker); return RestoreEnd.GAVE_UP }
                else -> Unit
            }
        }
        return RestoreEnd.GAVE_UP
    }

    /** Ownership put back exactly as it was before the toggle, marker cleared. Call with [reviveLock] held. */
    private fun finishRestored(context: Context, prefs: AppPreferences, marker: JoinToggleMarker) {
        // The marker's prior, which a toggle already in flight kept (begin does not overwrite a pending one).
        prefs.setWirelessDebuggingEnabledByUs(marker.priorEnabledByUs())
        marker.clear()
    }

    /** [finishRestored] for a caller outside the lock: re-checks the marker inside it. False only when the lock was busy (the next recovery tick finds the switch on and finishes). */
    private fun finishRestoredIfStillPending(context: Context, marker: JoinToggleMarker) {
        reviveLock.withLockIfFree(onBusy = { null }) {
            if (marker.isPending()) finishRestored(context, AppPreferences(context), marker)
            true
        } // a busy lock only delays the bookkeeping: the next recovery tick finds the switch on and finishes
    }

    private fun renewMarker(context: Context, marker: JoinToggleMarker) {
        if (!marker.renew()) timeline(context, SafeLine.of(AdbLines.JT_RENEW_FAIL))
    }

    /** Any doubt reads as a call, as in [AdbSettingsWriter]. */
    private fun isCallInProgress(context: Context): Boolean =
        runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(context) }.getOrDefault(true)

    /** An always-on line: the transport timeline in every report, and the debug log. */
    private fun timeline(context: Context, line: SafeLine) {
        SetupLog.i(SetupTag.ADB_SHELL, line)
        runCatching { TransportTimeline.event(context, line) }
    }

    /** What recovery should do next; [needsFallback] means the app's own 1 was refused and the recorder/shell must try outside the lock. */
    internal class RecoverStep(val note: SafeLine?, val needsFallback: Boolean = false, val wroteOn: Boolean = false) {
        /** The note as text, for the callers that still read it so. */
        val line: String? get() = note?.render()
    }

    /**
     * Repairs a join toggle that was cut short (the process died between the 0 and the 1, or the 1 was refused): the marker
     * says it was in flight; if the switch still reads off and the user has not turned it off since, it is written back on;
     * ownership is put back exactly as it was and the marker cleared (review H2). Cheap and safe to call often; never throws.
     * Never while the revival lock is held elsewhere (it tries again at the next call). Returns a line for the journal, or null.
     * The app's own write goes first inside the lock; the recorder and the shell, if needed, run outside it.
     */
    fun recoverInterruptedJoinToggleLine(context: Context, adbMode: Boolean = true, onAndroidRefused: () -> Unit = {}): SafeLine? = runCatching {
        val marker = JoinToggleMarker(context)
        if (!marker.isPending()) return@runCatching null
        var step: RecoverStep? = null
        reviveLock.withLockIfFree(onBusy = { null }) { step = recoverStep(context, adbMode); null }
        val taken = step ?: return@runCatching null
        val note = taken.note
        if (!taken.needsFallback) return@runCatching if (taken.wroteOn && note != null) SafeLine.of(KeepAliveLines.JT_WITH_NOTE, Arg.line(note), Arg.line(restoreReadBackNote(context, onAndroidRefused))) else note
        when (restoreOnFallback(context, marker)) {
            RestoreEnd.ON -> SafeLine.of(KeepAliveLines.JT_FALLBACK_ON, Arg.line(restoreReadBackNote(context, onAndroidRefused)))
            RestoreEnd.USER_OFF -> SafeLine.of(KeepAliveLines.JT_USER_OFF)
            RestoreEnd.GAVE_UP -> SafeLine.of(KeepAliveLines.JT_GAVE_UP) // marker stays
        }
    }.getOrNull()

    /**
     * The locked part of [recoverInterruptedJoinToggle], without the fallback (null line = nothing to say). The marker is read AGAIN
     * here: two recoveries (the tick's and the relaunch's) can both pass the cheap look outside, and the second must find the
     * marker the first cleared and do nothing, not read it as stale and re-record our switch as the user's (review N1).
     */
    internal fun recoverInterruptedJoinToggleLocked(context: Context, adbMode: Boolean): String? = recoverStep(context, adbMode).line

    internal fun recoverStep(context: Context, adbMode: Boolean): RecoverStep {
        val marker = JoinToggleMarker(context)
        if (!marker.isPending()) return RecoverStep(null)
        val prefs = AppPreferences(context)
        // The shell's read where the app's own is redacted (QPR3); null when nothing could say.
        val wdState = WirelessDebuggingReading.state(context)
        val raw = when (wdState) {
            WdState.ON -> 1
            WdState.OFF -> 0
            WdState.UNKNOWN, WdState.NO_INFO -> null
        }
        val now = System.currentTimeMillis()
        // While the switch was unreadable a change may have gone unseen: the user may have acted, which is not ours to undo.
        val userOff = prefs.wasWirelessDebuggingTurnedOffByUser() || userOffPending.isPending() || WdWaiting.isWaiting(context) || marker.changeSeen() || (marker.isUnreadable() && marker.watchGapSeen())
        val age = marker.ageMs(now)
        val stale = age == null || age !in 0..JoinToggleRecovery.MAX_FRESH_MS
        // Nothing could read the switch: it is never switched on blind (it may be on, or the user's off), and the marker is
        // NOT cleared: the switch may still be off by our hand. It is kept, its time renewed while the watch is continuous,
        // until a read comes back (then: off and no change seen = switch on, otherwise leave it as the user has it).
        if (raw == null && !stale && !userOff) {
            // No answer is as unreadable as an unreadable one: a change during it is just as unseen.
            marker.markUnreadable()
            // Said once per state, not at every tick: a swipe of the notification must not be undone a minute later.
            val stateChanged = marker.lastUnreadableState() != wdState.name
            if (stateChanged) {
                marker.noteUnreadableState(wdState.name)
                if (wdState == WdState.UNKNOWN) AdbWriteBlockNotice.askToSwitchOn(context, WdAsk.CHECK)
            }
            // No bound while the watch is continuous: a gap or an unseen change sets "change seen" instead, and nothing lets go silently.
            renewMarker(context, marker)
            return RecoverStep(if (stateChanged) SafeLine.of(if (wdState == WdState.UNKNOWN) KeepAliveLines.JT_UNREADABLE_ASK else KeepAliveLines.JT_UNREADABLE, Arg.code(wdState)) else null)
        }
        var wrote = false
        val action = JoinToggleRecovery.decide(markerPending = true, wdRaw = raw, userTurnedOff = userOff, ageMs = age, adbMode = adbMode)
        if (action == JoinToggleRecovery.Action.WAIT) return RecoverStep(null)
        // BabApps #554: a sync (restoreTo 0) is finished its own way; a toggle that meant to trust this network trusts it first.
        JoinTrustRecovery.before(context, marker, raw, stale = stale, userOff = userOff)?.let { return RecoverStep(it.line, wroteOn = it.wroteOn) }
        if (action == JoinToggleRecovery.Action.SWITCH_ON_AND_RESTORE) {
            if (waitingForWifi(context)) {
                // Like a call wait: nothing written, the marker kept fresh, the next tick or Wi-Fi join goes on.
                renewMarker(context, marker)
                val first = marker.lastUnreadableState() != "NO_WIFI"
                marker.noteUnreadableState("NO_WIFI")
                return RecoverStep(if (first) SafeLine.of(KeepAliveLines.JT_NO_WIFI) else null)
            }
            // A call is no reason to leave it off: the app's own write is allowed through one (it undoes our own off).
            val result = restoreOnAppFirst(context, marker) // null: the user switched it off just now, so it is only restored below
            if (result != null && !result.written && !result.alreadySet) return RecoverStep(null, needsFallback = true)
            wrote = result?.written == true // already on: nothing was written
        }
        val prior = marker.priorEnabledByUs()
        // A stale marker whose prior was not ours: who owns the switch now is unknown, so it stays the user's until the
        // switch observer next sees a real change (review N2). Persisted before the marker is cleared.
        if (stale && !prior) marker.holdAsUsers()
        prefs.setWirelessDebuggingEnabledByUs(prior)
        marker.clear()
        return RecoverStep(
            if (stale) SafeLine.of(
                if (prior) KeepAliveLines.JT_STALE else KeepAliveLines.JT_STALE_USERS,
                KeepAliveJoinWords.nullable(raw), KeepAliveJoinWords.nullableMs(age), Arg.flag(prior),
            )
            else if (wrote) SafeLine.of(KeepAliveLines.JT_SWITCHED_ON, Arg.code(action), KeepAliveJoinWords.nullable(raw), Arg.flag(prior))
            else SafeLine.of(KeepAliveLines.JT_LEFT, Arg.code(action), KeepAliveJoinWords.nullable(raw), Arg.flag(userOff), Arg.flag(prior)),
            wroteOn = wrote,
        )
    }

    /** A write we marked as ours that never happened must not make the user's next change look like ours: only [value]'s mark goes. */
    internal fun unmarkOwnWirelessDebuggingWrite(value: Int) {
        WdLedger.current().unmarkOwn(value)
    }

    internal const val JOIN_TOGGLE_OFF_MS = 1_000L
    private const val JOIN_TOGGLE_READBACK_MS = 3_000L
    private const val JOIN_TOGGLE_ON_TRIES = 3
    private const val JOIN_TOGGLE_STEP_MS = 100L
    private const val RESTORE_READBACK_MS = 1_000L

    /** One deadline over all the recorder/shell tries of a join toggle's 1. */
    private const val JOIN_TOGGLE_FALLBACK_MS = 20_000L

    /** Asks the recorder to approve the current Wi-Fi. False when not allowed, or when it did not work. */
    private fun approveNetworkViaRecorder(
        context: Context,
        prefs: AppPreferences,
        gate: WirelessDebuggingEnable,
    ): Boolean {
        val recorder = com.baba.callvault.server.RecorderConnection.service
        val mode = prefs.getPrivilegedMode()
        if (!NetworkApprovalPolicy.mayApprove(
                settingOn = prefs.isWifiNetworkAutoApproveEnabled(),
                builtInMode = com.baba.callvault.data.ModeCapability.WIRELESS_DEBUGGING_CONTROL
                    .isAvailable(mode, android.os.Build.VERSION.SDK_INT),
                recorderAlive = recorder?.asBinder()?.isBinderAlive == true,
                gate = gate,
            )
        ) return false
        val alwaysAllow = NetworkApprovalPolicy.ALWAYS_ALLOW
        val answer = runCatching { recorder?.approveWirelessDebuggingNetwork(alwaysAllow) }
            .onFailure { SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.RECORDER_APPROVE_FAILED, Arg.failure(it))) }
            .getOrNull()
        val approved = NetworkApprovalPolicy.approved(answer)
        SetupLog.i(
            SetupTag.ADB_SHELL,
            if (answer == null) SafeLine.of(SetupLines.APPROVING_WIFI_NO_ANSWER, Arg.flag(alwaysAllow))
            else SafeLine.of(SetupLines.APPROVING_WIFI, Arg.flag(alwaysAllow), AdbWords.named<com.baba.callvault.server.NetworkApproval>(answer)),
        )
        return approved
    }

    /**
     * Whether this moment is one CallVault may borrow the user's Wireless debugging switch for.
     *
     * Kept next to its two callers rather than inside [LoopbackBorrowPolicy] so the policy itself stays
     * free of `Context` and every branch of it is unit-tested.
     */
    private fun mayBorrowWirelessDebugging(context: Context): Boolean = LoopbackBorrowPolicy.mayBorrow(
        offlineRecordingOn = runCatching { AppPreferences(context).isOfflineRecordingEnabled() }.getOrDefault(false),
        usbDebuggingOn = isUsbDebuggingEnabled(context),
        loopbackArmed = isLoopbackArmed(context),
    )

    // -------- Telling our own writes apart from the user's
    //
    // CallVault turns Wireless debugging on and off itself, so a watcher on that setting cannot simply
    // react to every change — it would fight its own bootstrap, switching off the very thing it just
    // switched on. Recording each write lets a change be attributed: if it matches what we just wrote,
    // it is ours; anything else came from the user (or another app), and only then is it acted on.

    /**
     * Set while code runs on behalf of a button the user pressed — pairing, enabling off-Wi-Fi recording, the
     * notification's "turn it back on" — so a Wireless-debugging switch the user turned off may be switched on
     * for it. Thread-scoped because those paths reach [enableWirelessDebugging] through several layers on one
     * worker thread; everything else (the keep-alive, recovery) runs without it and respects the user.
     */
    private val userRequest = ThreadLocal<Boolean>()

    private val enableForbidden = ThreadLocal<Boolean>()

    /**
     * Set while the revival cycle puts back the switch it has just turned off itself: that off is ours, whatever the observer
     * could read. Reachable only on builds whose app read is truthful or whose cycle started from a read of "on": the revival
     * policy starts a cycle only when the app's own read says on, and on a build that redacts that read it never does (it
     * chooses ENABLE instead). Starting the cycle from the shell's read there would not help: the cycle's off half is the app's
     * own write, which such a build refuses (`WritePlan.APP_ONLY`), so it could not begin. The token is kept for the builds
     * where the cycle can run; on the others the own-write proof recorded by [cycleOffWrite] does the same job.
     */
    private val ownCycle = ThreadLocal<Boolean>()

    private fun <T> asOwnCycle(block: () -> T): T {
        val previous = ownCycle.get()
        ownCycle.set(true)
        try {
            return block()
        } finally {
            ownCycle.set(previous)
        }
    }

    /** False while [withoutEnablingWirelessDebugging] is running on this thread. */
    internal fun wirelessDebuggingEnableAllowed(): Boolean = enableForbidden.get() != true

    /** Runs [block] so that nothing on this thread may switch Wireless debugging on, whatever the settings say. */
    fun <T> withoutEnablingWirelessDebugging(block: () -> T): T {
        val previous = enableForbidden.get()
        enableForbidden.set(true)
        try {
            return block()
        } finally {
            enableForbidden.set(previous)
        }
    }

    /** Runs [block] as an explicit user request. See [userRequest]. Blocking, like everything it wraps. */
    fun <T> asUserRequest(block: () -> T): T {
        val previous = userRequest.get()
        userRequest.set(true)
        try {
            return block()
        } finally {
            userRequest.set(previous)
        }
    }

    /** Our own recent writes of the switch, one per value, live in the [WdLedger] (see [OwnWriteMarks] for why there are two). */
    private val firstOwnOnWriteAtMs = java.util.concurrent.atomic.AtomicLong(0L)

    /** When CallVault first marked a switch-on write in this process (a process lives from the boot at most), wall clock; null if none. */
    internal fun firstOwnOnWriteAtMs(): Long? = firstOwnOnWriteAtMs.get().takeIf { it != 0L }

    internal fun forgetFirstOwnOnWriteForTest() = firstOwnOnWriteAtMs.set(0L)

    private fun noteOwnOnWrite(value: Int) {
        if (value == 1) firstOwnOnWriteAtMs.compareAndSet(0L, System.currentTimeMillis())
    }

    internal fun markOwnWirelessDebuggingWrite(value: Int) {
        noteOwnOnWrite(value)
        WdLedger.attachedContext()?.let { runCatching { WdOwnWriteLog.note(it, value) } }
        WdLedger.current().markOwn(value)
        // No port-search reset here (N2-123): a mark is a claim before the write, not a change. The search is reset by a REAL
        // change: the observer seeing the value differ, or a write that came back written ([recordOurEnable], [confirmOwnWirelessDebuggingWrite]).
    }

    /** Marked before a write that may fail or take long; [confirmOwnWirelessDebuggingWrite] once it returned WRITTEN, [unmarkOwnWirelessDebuggingWrite] if not. */
    internal fun markOwnWirelessDebuggingWritePending(value: Int) {
        noteOwnOnWrite(value)
        WdLedger.attachedContext()?.let { runCatching { WdOwnWriteLog.note(it, value) } }
        WdLedger.current().markOwnPending(value)
    }

    internal fun confirmOwnWirelessDebuggingWrite(value: Int) {
        WdLedger.current().confirmOwn(value)
        // Written, so adbd really restarted its Wireless-debugging session: a new port, a failed search no longer holds.
        ConnectPortFinder.onWirelessDebuggingChanged()
    }

    /** True while a join toggle of ours is in its first moments: an off seen now is ours, however late it was read. */
    fun isOwnJoinToggleInFlight(context: Context): Boolean =
        runCatching { JoinToggleMarker(context).inFlight(System.currentTimeMillis()) }.getOrDefault(false)

    @Volatile private var ownAdbdRestartAtMs = 0L

    /**
     * How long after our own `tcpip:` / `usb:` a Wireless-debugging change is put down to it. Covers the arm
     * (about 2 s) plus the listener wait ([LOOPBACK_SELFHEAL_MS]).
     */
    private const val OWN_ADBD_RESTART_WINDOW_MS = 20_000L

    private fun markOwnAdbdRestart() {
        ownAdbdRestartAtMs = android.os.SystemClock.elapsedRealtime()
    }

    /** True when CallVault restarted adbd itself within [OWN_ADBD_RESTART_WINDOW_MS]. */
    fun didWeJustRestartAdbd(): Boolean =
        ownAdbdRestartAtMs != 0L &&
            android.os.SystemClock.elapsedRealtime() - ownAdbdRestartAtMs < OWN_ADBD_RESTART_WINDOW_MS

    /** A user-off verdict still settling (C99); the enable gate and adbd revival treat it as the user's off. */
    val userOffPending = UserOffPending()

    /** True when the current Wireless-debugging state is one CallVault itself just set. */
    fun didWeJustSetWirelessDebugging(enabled: Boolean): Boolean = WdLedger.current().isOwnRecent(if (enabled) 1 else 0)

    /**
     * Turns Wireless debugging OFF by writing adb_wifi_enabled=0. Requires WRITE_SECURE_SETTINGS.
     * Used by the persistent-server WD policy to keep WD off between uses once the daemon's binder is
     * connected (the daemon needs no ADB at record time). Returns true if WD is off after the call.
     *
     * NOTE: this drops the app's embedded ADB connection — only safe once the recorder daemon binder
     * is already connected (recording then flows over binder, not ADB).
     */
    fun disableWirelessDebugging(context: Context): Boolean {
        // Only a proven off is "already off": a hidden read goes on to the write, where the learning order protects it.
        if (WirelessDebuggingReading.state(context) == WdState.OFF) return true
        if (!hasWriteSecureSettings(context)) {
            decision(context, "disable", "NO_GRANT", SafeLine.of(AdbLines.EG_DIS_NO_GRANT))
            return false
        }
        if (AutoBlocker.isBlocking(context)) {
            decision(context, "disable", "AUTO_BLOCKER", SafeLine.of(AdbLines.EG_DIS_AUTO_BLOCKER))
            return false
        }
        markOwnWirelessDebuggingWrite(0)
        // On an Android 17 build not yet known, the app's own write goes FIRST: a refusal then changes nothing, where a
        // shell write first would switch it off and only then show that nothing could switch it back on (BabApps #407).
        val result = AdbSettingsWriter.write(context, AdbSettingsWriter.WD, "0", WritePlan.APP_FIRST_TO_LEARN)
        if (result.alreadySet) {
            // Already off by the trusted read: nothing written, nothing to undo.
            unmarkOwnWirelessDebuggingWrite(0)
            AppPreferences(context).setWirelessDebuggingEnabledByUs(false)
            return true
        }
        // An ambiguous answer (the recorder died with the write and nothing could read it back) may have been a real switch-off:
        // the mark stays, so the observer calls that off ours, and it is said in the log.
        if (result.ambiguous) {
            val line: SafeLine = SafeLine.of(AdbLines.EG_SWITCHOFF_AMBIGUOUS, AdbWords.trail(result.trail))
            SetupLog.i(SetupTag.ADB_SHELL, line)
            runCatching { TransportTimeline.event(context, line) }
        }
        if (result.outcome == WriteOutcome.BLOCKED) {
            if (!result.ambiguous) unmarkOwnWirelessDebuggingWrite(0)
            keepBecauseNothingCouldSwitchItOn(context, SafeLine.of(AdbLines.EG_KEEP_WHY_WRITE_REFUSED, AdbWords.trail(result.trail)))
            return false
        }
        if (!result.written) {
            if (!result.ambiguous) unmarkOwnWirelessDebuggingWrite(0)
            SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.DISABLE_WD_FAILED, Arg.code(result.outcome), AdbWords.trail(result.trail)))
            decision(context, "disable", "FAILED|${result.outcome}", SafeLine.of(AdbLines.EG_DIS_FAILED, Arg.code(result.outcome), AdbWords.trail(result.trail)))
            return false
        }
        AppPreferences(context).setWirelessDebuggingEnabledByUs(false)
        // Our own switch-off: proof that this off was not the user's, even when the observer could not read it.
        WirelessDebuggingReading.recordOff(context, nonUser = true)
        return true
    }

    /**
     * Owner decision 3 (2026-11-24): on a build that refuses the app's own write, a Wireless-debugging switch that
     * CallVault turned on is not switched off by CallVault, because once off nothing could switch it back on when the
     * recorder is gone. A switch the user turned off stays off; this is only about our own switch-off. Logged in the
     * always-on timeline, and the user is told once per build.
     */
    private fun keepBecauseNothingCouldSwitchItOn(context: Context, why: SafeLine) {
        val line: SafeLine = SafeLine.of(AdbLines.EG_KEPT_ON, Arg.code(WirelessDebuggingRelease.KEEP_CANNOT_RESTORE), Arg.line(why))
        SetupLog.i(SetupTag.ADB_SHELL, line)
        runCatching { TransportTimeline.event(context, line) }
        AdbWriteBlockNotice.tellOnce(context)
    }

    /**
     * Runs [block] as an ADB user, switching Wireless debugging back off when the last user finishes.
     *
     * **Every entry point that may need the ADB connection should go through this.** Wireless debugging
     * is turned on in exactly one place ([connectViaWirelessDebugging]) but used to be turned off in
     * quite another — the recorder launcher, once the daemon's binder arrived. So every other caller
     * that needed a connection (the USB-default probe, the log collector, the updater, the permissions
     * screen) turned it on and left it on. Measured on the OP9: a reconnect with no launch after it, and
     * `adb_wifi_enabled` still 1 three minutes later — an open network port outliving its purpose.
     *
     * The release is deliberately conditional on being the last user: [disableWirelessDebugging] drops
     * the app's embedded ADB connection, so releasing eagerly could cut it out from under a recording
     * being armed on another thread.
     */
    fun <T> asAdbUser(context: Context, reason: String, block: () -> T): T {
        WirelessDebuggingLease.acquire()
        try {
            return block()
        } finally {
            val last = WirelessDebuggingLease.release()
            SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.ADB_USER_DONE, AdbWords.cause(reason), Arg.flag(last)))
            if (last) releaseUnlessRecovering(context, reason)
        }
    }

    /**
     * The release at the end of an ADB use, except while our own switch is the way back to a recorder that is down (G04-C, #143):
     * [RecoveryReleaseHold]. Every reading that says "hold" is a positive one; a thrown or unknown read falls to the ordinary release.
     */
    private fun releaseUnlessRecovering(context: Context, reason: String) {
        if (holdsForRecovery(context)) {
            decision(context, "release", "held-recovery", SafeLine.of(AdbLines.EG_REL_HELD))
            return
        }
        releaseWirelessDebugging(context, reason)
    }

    /**
     * Whether the end-of-use release is held back now (G04-C, #143): the [RecoveryReleaseHold.Situation] built from the prefs, the ledger,
     * the recorder binder and the Wi-Fi reading. [recorderUp] and [wifi] are injectable so a test can drive every input.
     * A read that throws gives `false` (the ordinary release).
     */
    internal fun holdsForRecovery(
        context: Context,
        recorderUp: Boolean = RecorderConnection.isConnected,
        wifi: () -> WifiState = { WifiState.of(context) },
    ): Boolean {
        val situation = runCatching {
            val prefs = AppPreferences(context)
            RecoveryReleaseHold.Situation(
                builtInMode = !prefs.getPrivilegedMode().needsShizuku,
                recorderUp = recorderUp,
                recordingOn = prefs.isCarrierRecordingEnabled() || prefs.isVoipRecordingEnabled(),
                ownOnSwitch = WdLedger.of(context).mayReleaseOwnOn,
                wifi = wifi(),
            )
        }.getOrNull()
        return situation != null && RecoveryReleaseHold.holds(situation)
    }

    /**
     * What [releaseWirelessDebugging] would do now. Also read by Settings to show when Wireless debugging is
     * being left on (#30 follow-up).
     */
    fun releaseDecision(context: Context, plan: WirelessDebuggingPlan = wirelessDebuggingPlan(context)): WirelessDebuggingRelease {
        val prefs = AppPreferences(context)
        return WirelessDebuggingPolicy.releaseDecision(
            plan = plan,
            // Ours, and the user has not said they want it on (the ledger's answer to "may we switch it off").
            weEnabledIt = WdLedger.of(context).mayReleaseOwnOn && !JoinToggleMarker(context).treatsSwitchAsUsers(),
            neverTurnOff = prefs.isWirelessDebuggingNeverTurnOff(),
            cannotRestore = AdbSettingsWriter.cannotRestoreLater(context),
        )
    }

    /**
     * Switches Wireless debugging off if it is on and it is safe to do so, saying why when it is not.
     *
     * "WD only when needed" applies to **CallVault's own** use of the switch. A switch the user turned
     * on is theirs: they may be using adb from a PC, and taking it away a second later — which is what
     * #30 reported — is the app fighting its owner. Ownership is recorded in [enableWirelessDebugging]
     * and consulted here.
     *
     * It also respects the one case where switching off is destructive: `adbd` stops when its LAST transport goes away, and the daemon is a child of an adbd
     * shell, so dropping WD while it is the only transport kills the daemon. Measured on a Galaxy
     * S24 FE as a six-round relaunch loop that never reached "ready to record".
     */
    fun releaseWirelessDebugging(context: Context, reason: String, ownDaemonStillUp: Boolean = true, endOfCallInDuringCallsMode: Boolean = false) {
        val cause = AdbWords.cause(reason)
        if (WirelessDebuggingReading.state(context) == WdState.OFF) {
            decision(context, "release", "ALREADY_OFF", SafeLine.of(AdbLines.EG_REL_ALREADY_OFF, cause))
            return
        }

        // With our own daemon gone (a change to Shizuku mode) nothing of ours rides on adbd's last transport (BabApps #424).
        // G04-E (#124, design §7.4): in "only during calls" the recorder is idle and ending it is the point, so after a call the switch may go
        // off even when it is adbd's only transport. Only that caller says so; every other release keeps the transport rule.
        val plan = releasePlan(ownDaemonStillUp, endOfCallInDuringCallsMode) { wirelessDebuggingPlan(context) }
        val release = releaseDecision(context, plan)
        // Always on, once per change of decision (BabApps #419); the reason of the caller rides on the line but is not part of the key.
        fun said(why: AdbLines) =
            decision(context, "release", "$release|$plan", SafeLine.of(AdbLines.EG_REL, Arg.code(release), cause, Arg.code(plan), AdbWords.word(why)))
        when (release) {
            WirelessDebuggingRelease.LEAVE_SETTING_ON -> {
                said(AdbLines.EG_REL_NEVER_OFF)
                return
            }
            WirelessDebuggingRelease.LEAVE_USERS_SWITCH -> {
                said(AdbLines.EG_REL_USER_SWITCH)
                return
            }
            WirelessDebuggingRelease.KEEP_ONLY_TRANSPORT -> {
                said(AdbLines.EG_REL_ONLY_TRANSPORT)
                return
            }
            WirelessDebuggingRelease.KEEP_CANNOT_RESTORE -> {
                keepBecauseNothingCouldSwitchItOn(context, SafeLine.of(AdbLines.EG_KEEP_WHY_RELEASE, cause))
                return
            }
            WirelessDebuggingRelease.SWITCH_OFF -> Unit
        }
        if (disableWirelessDebugging(context)) {
            decision(context, "release", "$release|$plan|off", SafeLine.of(AdbLines.EG_REL, Arg.code(release), cause, Arg.code(plan), AdbWords.word(AdbLines.EG_REL_SWITCHED_OFF)))
        } else {
            decision(context, "release", "$release|$plan|failed", SafeLine.of(AdbLines.EG_REL, Arg.code(release), cause, Arg.code(plan), AdbWords.word(AdbLines.EG_REL_COULD_NOT)))
        }
    }

    /**
     * The plan a release works from: the ordinary one (it keeps WD up while it is adbd's only transport) unless nothing of ours rides on it
     * ([ownDaemonStillUp] false) or the caller is the end of a call in "only during calls" ([endOfCall], §7.4). [ordinary] is read only when needed.
     */
    internal fun releasePlan(ownDaemonStillUp: Boolean, endOfCall: Boolean, ordinary: () -> WirelessDebuggingPlan): WirelessDebuggingPlan =
        if (ownDaemonStillUp && !endOfCall) ordinary() else WirelessDebuggingPlan.DROP_USB_KEEPS_ADBD

    /** The once-per-process line of the grant skip (N2-062). */
    private val grantSkipSaid = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Test hook: a test JVM runs many "processes", each says the skip once. */
    internal fun forgetGrantSkipForTest() { grantSkipSaid.set(false) }

    /**
     * While connected, grant ourselves WRITE_SECURE_SETTINGS via our own ADB shell so we can
     * re-enable Wireless debugging on future boots. Idempotent; no-op once already granted.
     */
    internal fun grantSecureSettingsIfNeeded(context: Context) {
        if (hasWriteSecureSettings(context)) {
            com.baba.callvault.system.permissions.GrantObservations.observe(context)
            return
        }
        // N2-062 (G06-C): a phone whose OWN property says the shell is blocked can only refuse; skip the round trip (up to 4 s
        // inside the connect lock on every connect). Only the property decides: every other phone grants inline as before.
        val oemProperty = if (com.baba.callvault.server.DebugFaults.current().has(com.baba.callvault.server.DebugFaults.Fault.GRANT_BLOCKED)) "true"
        else getSystemProperty(ShellGrantGate.OPPO_PROPERTY)
        if (ShellGrantGate.skipsGrant(oemProperty)) {
            if (grantSkipSaid.compareAndSet(false, true)) {
                SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.GRANT_SKIPPED_BLOCKED, Arg.code(oemGate(context))))
            }
            return
        }
        // READ the command's output, don't just drain it: several OEMs refuse a grant from the shell, and the
        // refusal arrives as a SecurityException on this stream. Without it, a user whose phone blocks the
        // grant saw "setup done" and a recorder that never worked, with nothing anywhere naming the cause.
        val output = GrantRead.bounded(context)
        // The read-back is the only proof: a grant can print nothing and still not land (reported on HyperOS).
        val held = hasWriteSecureSettings(context)
        com.baba.callvault.system.permissions.GrantObservations.observe(context)
        val state = ShellGrantGate.fromGrantAttempt(output, held)
        runCatching { AppPreferences(context).setShellGrantState(state.name) }
        when (state) {
            ShellGrantGate.ShellGrantState.ALLOWED ->
                SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.GRANTED))
            ShellGrantGate.ShellGrantState.BLOCKED ->
                SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.GRANT_BLOCKED, Arg.code(oemGate(context)), Arg.skeleton(output.trim().take(200))))
            ShellGrantGate.ShellGrantState.UNKNOWN ->
                SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.GRANT_SAID_NOTHING, Arg.skeleton(output.trim().take(200))))
        }
    }

    /**
     * What we know about this phone letting the shell grant CallVault its privilege — see [ShellGrantGate].
     *
     * The OEM property wins when it exists (it is the phone stating it outright, and it is live); otherwise
     * we report what the last real grant attempt showed.
     */
    fun shellGrantState(context: Context): ShellGrantGate.ShellGrantState {
        val fromProperty = ShellGrantGate.fromOemProperty(getSystemProperty(ShellGrantGate.OPPO_PROPERTY))
        if (fromProperty != ShellGrantGate.ShellGrantState.UNKNOWN) return fromProperty
        val remembered = runCatching { AppPreferences(context).getShellGrantState() }.getOrNull()
        return runCatching { ShellGrantGate.ShellGrantState.valueOf(remembered.orEmpty()) }
            .getOrDefault(ShellGrantGate.ShellGrantState.UNKNOWN)
    }

    /** Which OEM's Developer-options switch to name when [shellGrantState] says the shell is blocked. */
    fun oemGate(context: Context): ShellGrantGate.OemGate = ShellGrantGate.oemGate(
        manufacturer = android.os.Build.MANUFACTURER.orEmpty(),
        oemProperty = getSystemProperty(ShellGrantGate.OPPO_PROPERTY),
        miuiProperty = getSystemProperty(ShellGrantGate.XIAOMI_PROPERTY),
    )

    /**
     * Silently re-grants WRITE_SECURE_SETTINGS after an install-over dropped it — but ONLY over a
     * transport that is ALREADY up, so it never restarts adbd (which would kill a warm daemon). This is
     * the common post-update state: the daemon survived the update (recording still flows over its
     * binder) and Wireless debugging is still ON (it couldn't be turned off without the very grant we
     * lost), so [ensureConnected] connects with NO `adb_wifi` write and self-grants via
     * [grantSecureSettingsIfNeeded]. If nothing safe is up (WD off + loopback not armed), we do NOTHING
     * here — enabling WD would churn adbd — and the Home banner asks the user to toggle WD once.
     *
     * Call OFF the main thread. Returns true if the grant is present afterwards.
     */
    fun tryHealWriteSecureSettings(context: Context): Boolean {
        if (hasWriteSecureSettings(context)) return true
        val offline = AppPreferences(context).isOfflineRecordingEnabled()
        // Heal only over an already-live transport — never toggle WD here (adbd restart risks the daemon).
        val transportUp = WirelessDebuggingReading.state(context) == WdState.ON || (offline && isLoopbackArmed(context))
        if (!transportUp) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.HEAL_NO_TRANSPORT))
            return false
        }
        SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.HEAL_OVER_LIVE))
        ensureConnected(context)   // connects without a WD write and self-grants via grantSecureSettingsIfNeeded
        val healed = hasWriteSecureSettings(context)
        if (healed) {
            SetupLog.i(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.HEAL_OK))
        } else {
            SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(SetupLines.HEAL_FAILED))
        }
        return healed
    }
}
