/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.PairingProbeGate
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import kotlinx.coroutines.delay

/**
 * The phone's [HopSteps] for one refresh pass (BabApps #496, design E2 §1.5). Each step is a thin call into [AdbShell]'s bounded entries or a
 * memory read; the order, the stops and the clean-up are [PairingHop]'s and are tested there.
 *
 * The composed call veto V reads memory only: a live call or recording, the probe gate cancelled by a call's bring-up, or a call signal since this
 * pass began ([DuringCallsWd.signalSince]). Every lock wait ends at [LOCK_WAIT_MS] or when V says so.
 */
internal class PairingHopRealSteps(
    private val context: Context,
    private val signalToken: Long,
    private val gate: PairingProbeGate,
) : HopSteps {
    private val startedAt = SystemClock.elapsedRealtime()
    private val gateFinished = java.util.concurrent.atomic.AtomicBoolean(false)
    private val truth by lazy { PairingTruthReaders.real(context) }

    override fun vetoed(): Boolean =
        runCatching { CallBlockReason.nowInLock(context) != null }.getOrDefault(true) || gate.isCancelled() || DuringCallsWd.signalSince(signalToken)

    private fun stopFor(waitStart: Long): Boolean = vetoed() || elapsedMs() - waitStart > LOCK_WAIT_MS

    override fun elapsedMs(): Long = SystemClock.elapsedRealtime() - startedAt
    override fun nowWall(): Long = System.currentTimeMillis()
    override fun bootCount(): Int = BootCount.now(context)
    override suspend fun pause(ms: Long) = delay(ms)

    override fun connectViaWirelessDebugging(): Boolean =
        DuringCallsWd.whileOwnEnableAllowed { AdbShell.pairingEnableAndConnect(context) { vetoed() } }

    override fun fireTcpip(): FireResult {
        val waitStart = elapsedMs()
        return AdbShell.pairingFireTcpip(context) { stopFor(waitStart) }
    }

    /** Asks the call veto first (M2): a ring that came since the last try ends the hop's connecting at once, and the try itself is one second at most. */
    override fun connectLoopbackOnce(): Boolean = !vetoed() && AdbShell.pairingConnectLoopbackOnce(context)

    override fun foreignTcpListener(): Boolean = AdbShell.pairingForeignTcpListener()

    override fun currentNetworkHash(): String? = runCatching { DuringCallsTrustStore.hashOfCurrent(context) }.getOrNull()

    override fun tellListenerStuck() {
        runCatching { com.baba.callvault.system.health.SilentFailureNotifier.noteListenerStuck(context) }
            .onFailure { say(SafeLine.of(WdLines.DC_NOTICE_FAILED, Arg.cls(it))) }
    }

    override fun clearListenerStuck() {
        runCatching { com.baba.callvault.system.health.SilentFailureNotifier.clearListenerStuck(context) }
    }

    /** No binder or a dead one is lost; a live one must answer a ping within [PING_CAP_MS], else unknown (a relaunch is idempotent, so unknown is treated as lost). */
    override fun recorderState(): RecorderState {
        val service = RecorderConnection.service ?: return RecorderState.LOST
        val binder = runCatching { service.asBinder() }.getOrNull() ?: return RecorderState.UNKNOWN
        if (!binder.isBinderAlive) return RecorderState.LOST
        val ping = BoundedCall.run(BoundedName.RECORDER_PING, PING_CAP_MS) { runCatching { binder.pingBinder() }.getOrNull() }
        return if (ping is BoundedResult.Done && ping.value) RecorderState.ALIVE else RecorderState.UNKNOWN
    }

    override fun readTruth(): PairingRead = truth.read()

    /** Two bounded shell reads (2 s each, 64 KB at most), off the main thread, never kept: only the verdict's closed code leaves this. */
    override fun networkTrust(): PairingNetworkTrust.Verdict {
        val status = PairingTruthReaders.BoundedDumpSource(context, "cmd wifi status").text(MAX_WIFI_STATUS_BYTES)
        val dump = PairingTruthReaders.BoundedDumpSource(context, "dumpsys adb").text(PairingTruth.MAX_BYTES)
        return PairingNetworkTrust.judge(status, dump)
    }

    override fun closeUsb(): CloseResult {
        val waitStart = elapsedMs()
        return AdbShell.pairingCloseUsb(context) { stopFor(waitStart) }
    }

    override fun awaitAdbdBack(): Boolean {
        val deadline = SystemClock.elapsedRealtime() + ADBD_BACK_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (AdbShell.adbdState() == AdbdState.RUNNING) return true
            Thread.sleep(ADBD_POLL_MS)
        }
        return false
    }

    override fun finishGate() {
        if (gateFinished.compareAndSet(false, true)) gate.finish()
    }

    override fun relaunchRecorder(): Relaunch {
        val t0 = SystemClock.elapsedRealtime()
        // The relaunch waits for the heavy lock only while no call is up (round 1b): V ends the launcher's wait within one slice.
        val back = runCatching { com.baba.callvault.server.RelaunchLockStop.withStop({ vetoed() }) { RecorderBackend.ensureRunning(context, RELAUNCH_MS) } }.getOrDefault(false)
        return if (back) Relaunch.Back(SystemClock.elapsedRealtime() - t0) else Relaunch.NotBack(RelaunchFail.TIMEOUT)
    }

    /** One bounded ask for the keep-alive service's own recovery, only where the mode allows a relaunch ([PairingRecovery]). */
    override fun askRecovery() {
        PairingRecovery.run(
            verdict = DuringCallsWd.relaunchVerdict(context),
            startKeepAlive = { com.baba.callvault.services.recording.DaemonKeepAliveService.start(context) },
            say = { line -> say(line) },
        )
    }

    override fun releaseWirelessDebugging() {
        if (DuringCallsWd.signalSince(signalToken)) return // a call began: the call's own arm owns the switch now
        AdbShell.releaseWirelessDebugging(context, "call ended", endOfCallInDuringCallsMode = true)
    }

    override fun say(line: SafeLine) {
        runCatching { TransportTimeline.event(context, line) }
    }

    companion object {
        const val LOCK_WAIT_MS = 5_000L
        private const val PING_CAP_MS = 500L
        private const val MAX_WIFI_STATUS_BYTES = 32 * 1024
        private const val ADBD_BACK_MS = 3_000L
        private const val ADBD_POLL_MS = 250L
        private const val RELAUNCH_MS = 10_000L
    }
}

/** The dedicated reader of `dumpsys adb` (round 3 M3): bounded in bytes and time, over a connection that already exists, never logging what it read. */
internal object PairingTruthReaders {
    private const val READ_CAP_MS = 2_000L

    fun real(context: Context): PairingTruth = PairingTruth(
        source = BoundedDumpSource(context),
        ownKey = {
            runCatching { AndroidPubkeyEncoder.base64(AdbConnectionManager.getInstance(context).ownPublicKey() as java.security.interfaces.RSAPublicKey) }.getOrNull()
        },
        log = { runCatching { TransportTimeline.event(context, it) } },
    )

    internal class BoundedDumpSource(private val context: Context, private val command: String = "dumpsys adb") : DumpSource {
        /** The output as text, or null when the read failed, timed out or was cut short (a cut-short list could miss the entry). */
        fun text(maxBytes: Int): String? {
            val r = try { read(maxBytes) } catch (e: Exception) { return null }
            return if (r == null || r.truncated) null else String(r.bytes, Charsets.UTF_8)
        }

        override fun read(maxBytes: Int): DumpResult? {
            if (!AdbConnectionManager.getInstance(context).isConnected) return null
            val open = java.util.concurrent.atomic.AtomicReference<java.io.InputStream?>(null)
            val result = BoundedCall.run(BoundedName.PAIRING_DUMP, READ_CAP_MS, onTimeout = { runCatching { open.get()?.close() } }) {
                StreamDumpSource { AdbShell.openShell(context, command).openInputStream().also { open.set(it) } }.read(maxBytes)
            }
            return when (result) {
                is BoundedResult.Done -> result.value
                BoundedResult.NoValue -> null
                BoundedResult.TimedOut -> throw java.util.concurrent.TimeoutException()
                BoundedResult.Busy -> throw java.util.concurrent.TimeoutException()
                is BoundedResult.Threw -> throw result.error
            }
        }
    }
}
