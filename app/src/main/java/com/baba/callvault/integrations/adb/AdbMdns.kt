/*
 * AdbMdns — mDNS discovery for ADB wireless-debugging services.
 *
 * Ported from RikkaApps/Shizuku (Apache-2.0):
 *   manager/src/main/java/moe/shizuku/manager/adb/AdbMdns.kt
 * Adapted: LiveData Observer<Int> → a plain (Int) -> Unit callback, and namespaced
 * into the CallVault production integrations package. Behaviour (NsdManager discovery + resolve +
 * local-interface match + port-availability probe) is unchanged.
 *
 * KEY POINT vs libadb-android's bundled AdbMdns: the service type passed to
 * NsdManager is the FULL form `_adb-tls-pairing._tcp` / `_adb-tls-connect._tcp`
 * (with leading underscore and `._tcp`). libadb's constants are the bare
 * `adb-tls-pairing`, which NsdManager never matches — that is why discovery found
 * nothing in the first spike iteration.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LogKeyed
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LogTemplate
import com.baba.callvault.utils.safelog.templates.SetupLines
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

/**
 * The two ADB mDNS services we look for, as a closed set: the log prints [logKey] where the NsdManager type string would go
 * (`_adb-tls-connect._tcp`), so no text from the network reaches a line (BabApps #484 SJ1).
 */
enum class MdnsService(val type: String, override val logKey: String) : LogKeyed {
    CONNECT("_adb-tls-connect._tcp", "connect"),
    PAIRING("_adb-tls-pairing._tcp", "pairing"),
}

/** The name a discovery instance gives its NsdManager callbacks in the always-on journal (BabApps item 92): a closed set. */
enum class MdnsLabel(override val logKey: String) : LogKeyed {
    PROBE("probe"),
    DISCOVERY("discovery"),
}

/**
 * Discovers an ADB mDNS service of [service] and reports the resolved port via
 * [onPort]. A port of `-1` means the previously-found service was lost.
 *
 * Call [start] to begin discovery and [stop] when done. Discovery should be running
 * BEFORE the pairing service appears (i.e. before/while the user opens the phone's
 * "Pair device with pairing code" dialog), which is why callers keep it alive in a
 * service rather than firing it once on demand.
 */
class AdbMdns(
    context: Context,
    private val service: MdnsService,
    /** True while a run of failed searches is being kept quiet: the "Discovering" line is skipped too. */
    private val quiet: Boolean = false,
    /**
     * When set ("probe", "discovery"), every NsdManager callback is written to the log under this name, at a
     * level the always-on setup journal keeps. BabApps item 92: a phone where no pairing service was ever seen
     * needs to show whether discovery failed to start, found nothing, or found and lost something.
     */
    private val label: MdnsLabel? = null,
    /**
     * Take a service at one of this phone's own addresses even when nothing listens on 127.0.0.1 for its port (Q10, N2-034): a ROM whose
     * adbd binds only the Wi-Fi address. [resolvedHost] is then the only way to it, and [loopbackListening] is false. Off by default:
     * the loopback search still has to be able to run when a lingering advertisement points at a port nobody serves.
     */
    private val acceptAddressOnly: Boolean = false,
    private val onPort: (Int) -> Unit,
) {
    private val lifecycle = MdnsDiscoveryLifecycle()
    private var serviceName: String? = null

    /** False when the accepted service is only reachable at [resolvedHost], not on loopback. */
    @Volatile var loopbackListening: Boolean = true
        private set

    /** The address the accepted service resolved to (C115: a connect to it is the fallback when 127.0.0.1 is refused). */
    @Volatile var resolvedHost: String? = null
        private set
    private val listener = DiscoveryListener(this)
    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)

    fun start() {
        if (lifecycle.start() == MdnsDiscoveryLifecycle.Act.DISCOVER) {
            if (label != null) note('i', SetupLines.MDNS_DISCOVER_CALLED, Arg.code(service))
            else if (!quiet) SetupLog.d(TAG, SafeLine.of(SetupLines.MDNS_DISCOVERING, Arg.code(service)))
            nsdManager.discoverServices(service.type, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    /** One NsdManager callback, for the journal; nothing when this instance has no [label]. The template starts with `[{}] `, which takes the label. */
    private fun note(level: Char, template: LogTemplate, vararg args: Arg) {
        val name = label ?: return
        val line = SafeLine.of(template, Arg.code(name), *args)
        when (level) {
            'w' -> SetupLog.w(TAG, line)
            else -> SetupLog.i(TAG, line)
        }
    }

    /** A line that is written with the label's prefix when there is a label and without it when there is none. */
    private fun maybeLabelled(level: Char, labelled: LogTemplate, plain: LogTemplate, vararg args: Arg) {
        if (label != null) return note(level, labelled, *args)
        val line = SafeLine.of(plain, *args)
        if (level == 'w') SetupLog.w(TAG, line) else SetupLog.i(TAG, line)
    }

    fun stop() {
        if (lifecycle.stop() == MdnsDiscoveryLifecycle.Act.STOP_NOW) {
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
    }

    private fun onDiscoveryStart() {
        note('i', SetupLines.MDNS_STARTED, Arg.code(service))
        // A stop asked for before this arrived is carried out now (N2-122).
        if (lifecycle.discoveryStarted() == MdnsDiscoveryLifecycle.Act.STOP_NOW) {
            SetupLog.i(TAG, SafeLine.of(SetupLines.MDNS_LATE_START_STOPPED, Arg.code(service)))
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
    }

    private fun onDiscoveryStop() {
        lifecycle.discoveryStopped()
        note('i', SetupLines.MDNS_STOPPED, Arg.code(service))
    }

    private fun onServiceFound(info: NsdServiceInfo) {
        if (label != null) note('i', SetupLines.MDNS_SERVICE_FOUND, Arg.code(service))
        else SetupLog.d(TAG, SafeLine.of(SetupLines.MDNS_SERVICE_FOUND_PLAIN, Arg.code(service)))
        nsdManager.resolveService(info, ResolveListener(this))
    }

    private fun onServiceLost(info: NsdServiceInfo) {
        val wasAccepted = info.serviceName == serviceName
        note('i', if (wasAccepted) SetupLines.MDNS_SERVICE_LOST_ACCEPTED else SetupLines.MDNS_SERVICE_LOST)
        if (wasAccepted) onPort(-1)
    }

    /**
     * Takes the service, or says why not.
     *
     * Every outcome is logged, including the drops. This used to be one silent `if`, which is fine on
     * a phone you are holding and useless on a reporter's — see [MdnsServiceVerdict].
     */
    @Suppress("DEPRECATION")
    private fun onServiceResolved(resolvedService: NsdServiceInfo) {
        if (!lifecycle.isRunning) return
        val host = resolvedService.host?.hostAddress
        val port = resolvedService.port
        val verdict = MdnsServiceVerdict.of(
            hostAddress = host,
            isOneOfOurAddresses = { isOneOfOurAddresses(host) },
            isLoopbackPortTaken = { isLoopbackPortTaken(port) },
        )
        val addressOnly = acceptAddressOnly && MdnsServiceVerdict.usableByAddressOnly(verdict)
        if (verdict != MdnsServiceVerdict.ACCEPTED && !addressOnly) {
            SetupLog.w(
                TAG,
                if (host == null) SafeLine.of(SetupLines.MDNS_DROPPED_NO_ADDRESS, Arg.port(port), Arg.code(verdict))
                else SafeLine.of(SetupLines.MDNS_DROPPED, Arg.host(host), Arg.port(port), Arg.code(verdict)),
            )
            return
        }
        SetupLog.i(TAG, SafeLine.of(if (addressOnly) SetupLines.MDNS_ACCEPTED_ADDRESS_ONLY else SetupLines.MDNS_ACCEPTED, Arg.host(host.orEmpty()), Arg.port(port)))
        loopbackListening = !addressOnly
        serviceName = resolvedService.serviceName
        resolvedHost = host
        onPort(port)
    }

    /** Whether the resolved address belongs to this phone — i.e. it is our adb, not the neighbour's. */
    private fun isOneOfOurAddresses(hostAddress: String?): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces()
            .asSequence()
            .any { networkInterface ->
                networkInterface.inetAddresses.asSequence().any { it.hostAddress == hostAddress }
            }
    }.getOrElse {
        SetupLog.w(TAG, SafeLine.of(SetupLines.MDNS_ENUMERATE_FAILED, Arg.failure(it)))
        false
    }

    /**
     * Whether something is already listening on `127.0.0.1:port` — which for an advertised adb port
     * means a genuine local `adbd`. The probe is a bind that we EXPECT to fail.
     *
     * A ROM whose `adbd` binds only the Wi-Fi address makes this bind succeed, and the real service
     * then reads as fake ([MdnsServiceVerdict.NOTHING_LISTENING_ON_LOOPBACK]).
     */
    private fun isLoopbackPortTaken(port: Int): Boolean = try {
        ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", port), 1)
            false
        }
    } catch (e: IOException) {
        true
    }

    private class DiscoveryListener(private val adbMdns: AdbMdns) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) = adbMdns.onDiscoveryStart()
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            adbMdns.maybeLabelled('w', SetupLines.MDNS_START_FAILED_LABELLED, SetupLines.MDNS_START_FAILED, Arg.code(adbMdns.service), Arg.status(errorCode))
        }
        override fun onDiscoveryStopped(serviceType: String) = adbMdns.onDiscoveryStop()
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            adbMdns.maybeLabelled('w', SetupLines.MDNS_STOP_FAILED_LABELLED, SetupLines.MDNS_STOP_FAILED, Arg.code(adbMdns.service), Arg.status(errorCode))
        }
        override fun onServiceFound(serviceInfo: NsdServiceInfo) = adbMdns.onServiceFound(serviceInfo)
        override fun onServiceLost(serviceInfo: NsdServiceInfo) = adbMdns.onServiceLost(serviceInfo)
    }

    @Suppress("DEPRECATION")
    private class ResolveListener(private val adbMdns: AdbMdns) : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, i: Int) {
            SetupLog.w(TAG, SafeLine.of(SetupLines.MDNS_RESOLVE_FAILED, Arg.status(i)))
        }
        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) =
            adbMdns.onServiceResolved(nsdServiceInfo)
    }

    companion object {
        private val TAG = SetupTag.ADB_MDNS

        /** A failed search is reported at most this often while it keeps failing (issue #65's log). */
        private const val NOTHING_FOUND_LOG_INTERVAL_MS = 5 * 60_000L
        private val nothingFound = java.util.concurrent.ConcurrentHashMap<String, RepeatedWarning>()

        /** Tests only: the "nothing found" warnings are said at most every 5 minutes, and Robolectric's clock never passes them. */
        internal fun forgetForTest() = nothingFound.clear()

        /**
         * Blocks (up to [timeoutMs]) until an mDNS service of [service] is found,
         * returning its port or null on timeout. Must be called off the main thread.
         */
        fun discoverPort(context: Context, service: MdnsService, timeoutMs: Long): Int? =
            discoverEndpoint(context, service, timeoutMs)?.port

        /** What a discovery found: the address it resolved to (null when none), the port, and whether loopback answers for it. */
        data class Endpoint(val host: String?, val port: Int, val onLoopback: Boolean = true)

        /** As [discoverPort], with the address the service resolved to (null when it gave none). */
        fun discoverEndpoint(context: Context, service: MdnsService, timeoutMs: Long, acceptAddressOnly: Boolean = false): Endpoint? {
            val portRef = java.util.concurrent.atomic.AtomicInteger(-1)
            val latch = java.util.concurrent.CountDownLatch(1)
            val warning = nothingFound.getOrPut(service.type) { RepeatedWarning(NOTHING_FOUND_LOG_INTERVAL_MS) }
            val quiet = warning.isQuiet(android.os.SystemClock.elapsedRealtime())
            val mdns = AdbMdns(context, service, quiet, acceptAddressOnly = acceptAddressOnly) { port ->
                if (port > 0) {
                    portRef.set(port)
                    latch.countDown()
                }
            }
            mdns.start()
            return try {
                if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    // The line the reporter of #23 needed and did not have: the search ended with
                    // nothing, which is a different failure from a service found and rejected (logged
                    // above) and from a refused connection (logged by the caller).
                    // Reported once per few minutes while it keeps failing, with the count of quiet repeats.
                    warning.next(android.os.SystemClock.elapsedRealtime())?.let { repeats ->
                        SetupLog.w(
                            TAG,
                            if (repeats > 0) SafeLine.of(SetupLines.MDNS_NOTHING_ACCEPTED_REPEATS, Arg.code(service), Arg.ms(timeoutMs), Arg.count(repeats))
                            else SafeLine.of(SetupLines.MDNS_NOTHING_ACCEPTED, Arg.code(service), Arg.ms(timeoutMs)),
                        )
                    }
                    null
                } else {
                    warning.reset()
                    portRef.get().takeIf { it > 0 }?.let { Endpoint(mdns.resolvedHost, it, mdns.loopbackListening) }
                }
            } finally {
                mdns.stop()
            }
        }
    }
}
