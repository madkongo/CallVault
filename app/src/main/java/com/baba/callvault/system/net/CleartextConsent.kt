/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import java.net.URI
import java.net.URL
import java.net.UnknownHostException

/**
 * Plain http to the user's own transcription server (#67; W3-G13 §2.5, §16.5, §17.6 and the G13 carry line r4 LOW-4).
 *
 * Only loopback never asks. Every other http host, PRIVATE or not, is sent to only with an OK the user gave for exactly
 * this (host and port, network): the same `192.168.1.5` on another Wi-Fi is another device, and another port on it is
 * another server (security r1 LOW-3). The OK is stored next to the custom URL, keyed by a salted network key (never the
 * BSSID), and is void as soon as the URL's host or port changes.
 */
object CleartextConsent {

    /** Where the OKs live (the app's prefs in production). */
    interface Store {
        /** The origin (`host:port`, [originOf]) the stored OKs are for, or null when there are none. */
        fun consentOrigin(): String?

        /** Each network the OK holds on, and whether the host resolved PRIVATE when the user gave it (security r1 MEDIUM-1). */
        fun consentNetworks(): Map<String, Boolean>

        /** The user's OK for [origin] on [networkKey], given while its host was [wasPrivate] (what the dialog told them). */
        fun grant(origin: String, networkKey: String, wasPrivate: Boolean)
    }

    /** What the custom URL needs before anything is sent over it, for the settings field and the send. */
    sealed interface Status {
        /** https, or http to loopback: no question. */
        data object NoQuestion : Status

        /** An OK is stored for this host on this network. */
        data object Allowed : Status

        /**
         * Ask first. [host] is shown; the OK is kept for [origin] (`host:port`). [networkKey] is null when this network cannot be
         * told apart: the OK can then not be kept.
         */
        data class Ask(val host: String, val isPrivate: Boolean, val networkKey: String?, val origin: String) : Status

        /** Not an address we can send to: refused before connecting. */
        data object Refused : Status

        /** The name did not resolve: a network error, as today; never a question, never a send. */
        data object Unresolved : Status
    }

    /** The lower-cased host of [url], or null when it has none. */
    fun hostOf(url: String): String? = runCatching { URI(url.trim()).host }.getOrNull()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** `host:port` of an http(s) [url], the port spelled out (80, 443 when absent), or null when it has no host. */
    fun originOf(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        val port = when {
            uri.port >= 0 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) -> HTTPS_PORT
            else -> HTTP_PORT
        }
        return "$host:$port"
    }

    private const val HTTP_PORT = 80
    private const val HTTPS_PORT = 443

    /**
     * The network key of an OK for every network (BabApps #640): "Always allow for this server". No real key can take it (they
     * start `wifi:`, `wifi-h:`, `cell:` or `vpn/`, [CleartextNetworkKey]); it lives in the same per-origin set, so it is void
     * when the address's host or port changes, exactly like the per-network OKs.
     */
    const val EVERY_NETWORK = "*"

    /** What [url] needs now. [networkKey] is read only when a question is possible. */
    fun status(url: String, store: Store, resolver: CleartextHost.Resolver, networkKey: () -> String?): Status {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return Status.Refused
        val scheme = uri.scheme?.lowercase() ?: return Status.Refused
        if (scheme == "https") return Status.NoQuestion
        if (scheme != "http") return Status.Refused
        val host = uri.host?.lowercase() ?: return Status.Refused
        val origin = originOf(url) ?: return Status.Refused
        return when (CleartextHost.classify(host, resolver)) {
            CleartextHost.HostClass.LOOPBACK -> Status.NoQuestion
            CleartextHost.HostClass.REFUSED -> Status.Refused
            CleartextHost.HostClass.UNRESOLVED -> Status.Unresolved
            CleartextHost.HostClass.PRIVATE -> askOrAllowed(host, origin, true, store, networkKey())
            CleartextHost.HostClass.NEEDS_CONSENT -> askOrAllowed(host, origin, false, store, networkKey())
        }
    }

    /**
     * Allowed only with an OK for this host on this network that still covers what the host is NOW (every send classifies it
     * again): an OK given while the name resolved PRIVATE ("on this network") does not cover a name that now resolves public,
     * which asks again with the public wording (security r1 MEDIUM-1; §16.5). An OK given for a public address covers a
     * private one too.
     */
    private fun askOrAllowed(host: String, origin: String, isPrivate: Boolean, store: Store, key: String?): Status {
        if (store.consentOrigin() == origin) {
            val networks = store.consentNetworks()
            // "Always allow for this server" (#640) holds on every network, an unreadable one included; the same private rule.
            if (covers(networks[EVERY_NETWORK], isPrivate)) return Status.Allowed
            if (key != null && covers(networks[key], isPrivate)) return Status.Allowed
        }
        return Status.Ask(host, isPrivate, key, origin)
    }

    /** An OK given while the host was [grantedWhilePrivate] covers what the host is now ([isPrivate]); null = no OK. */
    private fun covers(grantedWhilePrivate: Boolean?, isPrivate: Boolean): Boolean =
        grantedWhilePrivate != null && (isPrivate || !grantedWhilePrivate)

    /**
     * The send policy for the custom server: https always; http only to the configured host, and only when [status] says so.
     * A redirect hop to any other http host is refused, so a public https server can never move the transfer to a private
     * http one (security r2 nit).
     */
    class CustomServerPolicy(
        configuredUrl: String,
        private val store: Store,
        private val resolver: CleartextHost.Resolver,
        private val networkKey: () -> String?,
        /**
         * An origin (`host:port`) the user has just said "Send anyway" for in the settings Test, on a network whose key cannot
         * be read (so the OK could not be kept): allowed for that one test only. Null everywhere else.
         */
        private val pinnedOrigin: String? = null,
        /** The one-run OK (an unreadable network key); see [OneRunToken]. */
        private val oneRun: OneRunToken = HttpOneRun.token,
        /** The recording this send is for; the one-run token serves only that recording. */
        private val oneRunName: String? = null,
    ) : HttpsOnly.Policy {
        private val configuredHost = hostOf(configuredUrl)

        /** What this policy (one send) claimed the one-run token for: each later request is checked against both (security r3 LOW-E). */
        private var claimedOrigin: String? = null
        private var claimedPrivate = false

        /** Only for a network whose key cannot be read (an OK that could be kept never reaches here), and for one send. */
        private fun oneRunAllows(ask: Status.Ask): Boolean {
            if (ask.networkKey != null) return false
            val claimed = claimedOrigin
            if (claimed != null) return claimed == ask.origin && claimedPrivate == ask.isPrivate
            if (!oneRun.claim(ask.origin, ask.isPrivate, oneRunName)) return false
            claimedOrigin = ask.origin
            claimedPrivate = ask.isPrivate
            return true
        }

        override fun check(url: URL): HttpsOnly.Check {
            if (url.protocol.equals("https", ignoreCase = true)) return HttpsOnly.Check.Allowed
            if (!url.protocol.equals("http", ignoreCase = true)) return HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NOT_ALLOWED)
            val host = url.host?.lowercase()
            if (host == null || host != configuredHost) return HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NOT_ALLOWED)
            val status = status(url.toString(), store, resolver, networkKey)
            return when (status) {
                Status.NoQuestion, Status.Allowed -> HttpsOnly.Check.Allowed
                is Status.Ask -> if (pinnedOrigin != null && pinnedOrigin == originOf(url.toString())) HttpsOnly.Check.Allowed
                else if (oneRunAllows(status)) HttpsOnly.Check.Allowed
                else HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NEEDS_CONSENT)
                Status.Refused -> HttpsOnly.Check.Refused(HttpsOnly.RefusalCause.NOT_ALLOWED)
                Status.Unresolved -> throw UnresolvedHost()
            }
        }
    }

    /** A name that did not resolve within its bound: fails as a network error (retried as today). No host in the message. */
    class UnresolvedHost : UnknownHostException("the server's name did not resolve")
}
