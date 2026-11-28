/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.FailureText
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * Finds Wireless debugging's connect port, fully automatically (issue #65).
 *
 * The chain: the last port that worked → mDNS → a search of the loopback ports. Some ROMs never advertise
 * `_adb-tls-connect._tcp` (adbd announces it through the old `mdnsd`, which they do not run) while pairing,
 * advertised by system_server, works — so mDNS alone left those phones with no recorder at all.
 *
 * - **Last good port** first, with one quick probe: it holds until Wireless debugging or adbd restarts, so on
 *   most connects it saves the mDNS wait; when it is stale the probe is refused in about a millisecond.
 * - **mDNS** as before, with its timeout unchanged.
 * - **Loopback search** only when mDNS found nothing, adbd is not stopped, and no search has already failed in
 *   this Wireless-debugging session ([ConnectPortScanGate]). Bounded by [SCAN_BUDGET_MS].
 *
 * Callers have already made sure Wireless debugging reads on.
 */
internal object ConnectPortFinder {
    private const val TAG = "CV:ConnectPort"
    private const val LOOPBACK = "127.0.0.1"

    /** Workers for the search. Loopback connects are cheap; this is about thread cost, not the network. */
    private const val SCAN_THREADS = 48

    /** The search gives up after this, found or not. 📐 Not measured: ~28k refused loopback connects / 48 threads. */
    private const val SCAN_BUDGET_MS = 5_000L

    /** A loopback connect either succeeds or is refused at once; this only bounds a wedged stack. */
    private const val SCAN_CONNECT_TIMEOUT_MS = 150
    private const val SCAN_READ_TIMEOUT_MS = 500

    /** The quick look at the last good port before mDNS. */
    private const val LAST_GOOD_CONNECT_TIMEOUT_MS = 200
    private const val LAST_GOOD_READ_TIMEOUT_MS = 400

    enum class Source(val label: String) {
        LAST_GOOD("the last good port"),
        MDNS("mDNS"),
        SCAN("loopback search"),
    }

    /** [host] is what mDNS resolved the service to; null for the sources that only ever look at loopback. */
    data class Found(val port: Int, val source: Source, val host: String? = null)

    private val gate = ConnectPortScanGate()

    /** One line for the debug report: how the last search in this process ended. */
    @Volatile var lastOutcome: SafeLine = SafeLine.of(AdbLines.CP_NOT_RUN)
        private set

    /**
     * Finds the port, or null. Blocking: up to the mDNS timeout plus [SCAN_BUDGET_MS]; call off the main thread.
     *
     * @param excludePorts adbd's classic `tcpip` listeners (ours and whatever `service.adb.tcp.port` says):
     *   they answer the probe too, but they are not the Wireless-debugging port.
     */
    fun find(context: Context, mdnsTimeoutMs: Long, excludePorts: Set<Int>, adbd: AdbdState): Found? {
        val prefs = AppPreferences(context)
        val lastGood = prefs.getLastAdbConnectPort()?.takeIf { it !in excludePorts }
        if (lastGood != null && probe(lastGood, LAST_GOOD_CONNECT_TIMEOUT_MS, LAST_GOOD_READ_TIMEOUT_MS) == PortProbe.ADB_TLS) {
            return found(lastGood, Source.LAST_GOOD, null)
        }
        // adbd stopped: no service is advertised and none can answer, so do not spend the mDNS window on it (C65).
        // Only a PERSISTENT stop: one stopped reading is adbd mid-restart, and mDNS finds it once it is back (M1).
        if (StoppedAdbdWaits.persistentlyStopped(adbd, AdbShell.adbdStoppedForMs())) {
            val outcomeLine = SafeLine.of(AdbLines.CP_STOPPED_LONG, Arg.ms(StoppedAdbdWaits.GIVE_UP_AFTER_MS))
            val outcome = outcomeLine.render()
            if (outcome != lastOutcome.render()) AppLogger.w(TAG, outcome) // once per change, not on every retry
            lastOutcome = outcomeLine
            return null
        }
        // mDNS's port needs no second check: AdbMdns already accepts only a port something listens on at
        // 127.0.0.1 (MdnsServiceVerdict, the bind-must-fail probe), and the last good port was probed above.
        AdbMdns.discoverEndpoint(context, AdbMdns.TLS_CONNECT, mdnsTimeoutMs)?.let { (host, port) ->
            return found(port, Source.MDNS, null).copy(host = host)
        }
        // Which failure this is: mdnsd running means it advertises but something drops it; stopped or "(unset)"
        // (no such service on this ROM) means adbd had nobody to advertise through — #65's suspected cause.
        val mdnsd = runCatching { AdbShell.mdnsdStateForReport() }.getOrDefault("?")
        if (adbd == AdbdState.STOPPED) {
            val outcomeLine = SafeLine.of(AdbLines.CP_MDNS_ADBD_STOPPED, AdbWords.mdnsd(mdnsd))
            val outcome = outcomeLine.render()
            if (outcome != lastOutcome.render()) AppLogger.w(TAG, outcome) // once per change, not on every retry
            lastOutcome = outcomeLine
            return null
        }
        val session = sessionKey(context)
        val now = SystemClock.elapsedRealtime()
        if (!gate.mayScan(session, now)) {
            lastOutcome = SafeLine.of(AdbLines.CP_SKIPPED, AdbWords.mdnsd(mdnsd))
            if (gate.shouldLogSkip()) {
                TransportTimeline.event(context, SafeLine.of(AdbLines.CP_EV_SKIPPED))
                AppLogger.i(TAG, "mDNS found no connect port (init.svc.mdnsd: $mdnsd); not searching loopback again: it found nothing earlier in this Wireless-debugging session")
            }
            return null
        }
        return search(context, lastGood, excludePorts, session, now, mdnsd)
    }

    /** After an mDNS look found nothing, the next one waits (same Wi-Fi session, a few minutes) — M2. */
    private val lookGate = ConnectPortScanGate(ConnectBeforeEnable.MDNS_MISS_RETRY_MS)

    /**
     * The quick look made when `adb_wifi_enabled` reads off (C115): the last good port always (it costs ~1 ms when
     * stale), then mDNS for at most [mdnsTimeoutMs] — unless a look just came up empty in this Wi-Fi session, which
     * would only delay the enable rules by that window again on every call start. No loopback search. Never throws.
     */
    fun lookForConnectPort(context: Context, mdnsTimeoutMs: Long, excludePorts: Set<Int>, adbd: AdbdState): Found? = runCatching {
        val lastGood = AppPreferences(context).getLastAdbConnectPort()?.takeIf { it !in excludePorts }
        if (lastGood != null && probe(lastGood, LAST_GOOD_CONNECT_TIMEOUT_MS, LAST_GOOD_READ_TIMEOUT_MS) == PortProbe.ADB_TLS) {
            return@runCatching found(lastGood, Source.LAST_GOOD, null)
        }
        val session = sessionKey(context)
        val now = SystemClock.elapsedRealtime()
        if (!lookGate.mayScan(session, now)) {
            lastOutcome = SafeLine.of(AdbLines.CP_LOOK_SKIPPED)
            if (lookGate.shouldLogSkip()) AppLogger.i(TAG, "Not looking for a connect port through mDNS again yet: it found nothing in the last ${ConnectBeforeEnable.MDNS_MISS_RETRY_MS / 60_000} min on this network")
            return@runCatching null
        }
        val endpoint = AdbMdns.discoverEndpoint(context, AdbMdns.TLS_CONNECT, mdnsTimeoutMs)
        if (endpoint == null) {
            lookGate.recordFailure(session, now)
            lastOutcome = SafeLine.of(AdbLines.CP_LOOK_NONE, Arg.ms(mdnsTimeoutMs), Arg.code(adbd))
            return@runCatching null
        }
        lookGate.reset()
        found(endpoint.second, Source.MDNS, null).copy(host = endpoint.first)
    }.onFailure {
        AppLogger.w(TAG, "Looking for a connect port failed (${FailureText.describe(it)}); treating it as nothing answering")
    }.getOrNull()

    /** A TLS connect on [port] worked: remember it, and let the next miss search again. */
    fun recordSuccess(context: Context, port: Int) {
        runCatching { AppPreferences(context).setLastAdbConnectPort(port) }
        gate.reset()
        resume.reset()
    }

    /** Wireless debugging was switched (by anyone): adbd's port is new, so a failed search no longer holds. */
    fun onWirelessDebuggingChanged() {
        gate.reset()
        lookGate.reset()
        resume.reset()
    }

    /** A cut-short search's unasked ports, carried to the next attempt (BabApps item 143). */
    private val resume = ConnectPortScanResume()

    private fun search(
        context: Context,
        lastGood: Int?,
        excludePorts: Set<Int>,
        session: String,
        startedAt: Long,
        mdnsd: String,
    ): Found? {
        val plan = resume.plan(session, ConnectPortScan.order(lastGood, exclude = excludePorts))
        val ports = plan.ports
        // Always-on lines (the journal), so a debug report without debug logging still says how far each search got.
        AppLogger.i(TAG, "mDNS found no connect port (init.svc.mdnsd: $mdnsd); searching ${ports.size} loopback ports" +
            (if (plan.resumed) " (resuming a cut-short search, pass ${plan.pass})" else lastGood?.let { ", starting at the last good port :$it" } ?: ""))
        if (plan.resumed) TransportTimeline.event(context, SafeLine.of(AdbLines.CP_EV_RESUMING, Arg.seq(plan.pass), Arg.count(ports.size)))
        val result = ConnectPortScan.scan(ports, SCAN_THREADS, SCAN_BUDGET_MS) {
            probe(it, SCAN_CONNECT_TIMEOUT_MS, SCAN_READ_TIMEOUT_MS)
        }
        val detail = SafeLine.of(
            AdbLines.CP_DETAIL, Arg.count(result.open), Arg.count(result.probed), Arg.ms(result.tookMs),
            if (result.plainAdbPorts.isEmpty()) AdbWords.word(AdbLines.WORD_EMPTY)
            else Arg.line(SafeLine.of(AdbLines.CP_DETAIL_PLAIN, Arg.list(result.plainAdbPorts.map { Arg.port(it) }, ListSep.COMMA))),
        )
        val outcome = resume.record(session, plan, result)
        result.port?.let {
            TransportTimeline.event(context, SafeLine.of(AdbLines.CP_EV_FOUND, Arg.port(it), Arg.line(detail)))
            return found(it, Source.SCAN, detail)
        }
        when (outcome) {
            is ConnectPortScanResume.Outcome.Cut -> {
                // Not a miss: the gate stays open so the next keep-alive attempt carries on from here.
                lastOutcome = SafeLine.of(
                    AdbLines.CP_CUT, AdbWords.mdnsd(mdnsd), Arg.ms(SCAN_BUDGET_MS), Arg.count(outcome.asked), Arg.count(outcome.total),
                    Arg.line(detail), Arg.count(outcome.left), Arg.seq(outcome.pass),
                )
                TransportTimeline.event(context, SafeLine.of(AdbLines.CP_EV_BUDGET, Arg.count(outcome.asked), Arg.count(outcome.total), Arg.seq(outcome.pass), Arg.count(outcome.left)))
                AppLogger.w(TAG, "Loopback search ran out of budget (${outcome.asked} of ${outcome.total} ports asked; $detail); it resumes at the next attempt")
                return null
            }
            is ConnectPortScanResume.Outcome.GaveUp -> {
                gate.recordFailure(session, startedAt)
                lastOutcome = SafeLine.of(AdbLines.CP_GAVE_UP, AdbWords.mdnsd(mdnsd), Arg.seq(outcome.pass), Arg.line(detail), Arg.count(outcome.left))
                TransportTimeline.event(context, SafeLine.of(AdbLines.CP_EV_GAVE_UP, Arg.seq(outcome.pass), Arg.count(outcome.left)))
                AppLogger.w(TAG, "Loopback search gave up after ${outcome.pass} cut-short passes ($detail). Not searching again until Wireless debugging or the Wi-Fi network changes")
                return null
            }
            else -> Unit
        }
        gate.recordFailure(session, startedAt)
        val failure = "no port answered as Wireless debugging"
        lastOutcome = SafeLine.of(AdbLines.CP_FINISHED, AdbWords.mdnsd(mdnsd), Arg.line(detail))
        TransportTimeline.event(context, SafeLine.of(AdbLines.CP_EV_FINISHED, Arg.line(detail)))
        AppLogger.w(TAG, "Loopback search found no Wireless-debugging port: $failure ($detail). Not searching again until Wireless debugging or the Wi-Fi network changes")
        return null
    }

    private fun found(port: Int, source: Source, detailLine: SafeLine?): Found {
        val detail = detailLine?.let { " ($it)" } ?: ""
        lastOutcome = SafeLine.of(
            AdbLines.CP_FOUND, Arg.port(port),
            AdbWords.word(
                when (source) {
                    Source.LAST_GOOD -> AdbLines.CP_SRC_LAST_GOOD
                    Source.MDNS -> AdbLines.CP_SRC_MDNS
                    Source.SCAN -> AdbLines.CP_SRC_SCAN
                },
            ),
            detailLine?.let { Arg.line(SafeLine.of(AdbLines.CP_PAREN_DETAIL, Arg.line(it))) } ?: AdbWords.word(AdbLines.WORD_EMPTY),
        )
        // Every source is worth a line except mDNS, whose own "Accepted …" line already says it.
        if (source != Source.MDNS) AppLogger.i(TAG, "Connect port :$port from ${source.label}$detail")
        return Found(port, source)
    }

    private fun probe(port: Int, connectTimeoutMs: Int, readTimeoutMs: Int): PortProbe =
        AdbWireProbe.probe(LOOPBACK, port, connectTimeoutMs, readTimeoutMs)

    /** The Wi-Fi network(s) the phone is on: Wireless debugging's port belongs to one of these sessions. */
    @Suppress("DEPRECATION") // allNetworks: same reason as WifiState.of.
    private fun sessionKey(context: Context): String = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "?"
        cm.allNetworks
            .filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            .map { it.toString() }
            .sorted()
            .joinToString(",")
    }.getOrDefault("?")
}
