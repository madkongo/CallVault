/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import android.content.Context
import android.net.DnsResolver
import android.os.CancellationSignal
import com.baba.callvault.data.AppPreferences
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The Android side of [CleartextConsent]: the bounded name lookup, the prefs store and the send policy. */
object CustomServerNet {

    /** A name lookup is given this long (W3-G13 §16.5). Never on a call path: the transcription worker or the settings screen. */
    const val LOOKUP_BOUND_MS = 2_000L

    /**
     * [DnsResolver] (API 29+) with a cancellation signal, waited for at most [LOOKUP_BOUND_MS]: no thread of our own, and a
     * lookup that does not answer in time is cancelled and reads as failed (a network error, never a question or a send).
     * Never call it on the main thread: the platform delivers its answer through the main looper.
     */
    val resolver = CleartextHost.Resolver { host ->
        val latch = CountDownLatch(1)
        val answer = AtomicReference<List<ByteArray>?>(null)
        val cancel = CancellationSignal()
        val direct = Executor { it.run() }
        val started = runCatching {
            DnsResolver.getInstance().query(null, host, DnsResolver.FLAG_EMPTY, direct, cancel, object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(addresses: List<InetAddress>, rcode: Int) {
                    answer.set(addresses.map { it.address })
                    latch.countDown()
                }

                override fun onError(error: DnsResolver.DnsException) = latch.countDown()
            })
        }.isSuccess
        if (!started) return@Resolver null
        if (!latch.await(LOOKUP_BOUND_MS, TimeUnit.MILLISECONDS)) {
            cancel.cancel()
            return@Resolver null
        }
        answer.get()
    }

    /** The OKs, next to the custom URL in the app's prefs (device-only, never exported). */
    class PrefsStore(private val prefs: AppPreferences) : CleartextConsent.Store {
        override fun consentOrigin(): String? = prefs.getCustomHttpConsentOrigin()
        override fun consentNetworks(): Map<String, Boolean> = prefs.getCustomHttpConsentNetworks()
        override fun grant(origin: String, networkKey: String, wasPrivate: Boolean) = prefs.grantCustomHttpConsent(origin, networkKey, wasPrivate)
    }

    /** The send policy for the custom server at [url], as set on this phone now. */
    fun policy(context: Context, url: String, pinnedOrigin: String? = null, oneRunName: String? = null): HttpsOnly.Policy {
        val app = context.applicationContext
        return CleartextConsent.CustomServerPolicy(url, PrefsStore(AppPreferences(app)), resolver, { CleartextNetworkKey.current(app) }, pinnedOrigin, oneRunName = oneRunName)
    }

    /** What the settings field shows for [url] now. Blocking (a name lookup): call it off the main thread. */
    fun status(context: Context, url: String): CleartextConsent.Status {
        val app = context.applicationContext
        return CleartextConsent.status(url, PrefsStore(AppPreferences(app)), resolver) { CleartextNetworkKey.current(app) }
    }
}
