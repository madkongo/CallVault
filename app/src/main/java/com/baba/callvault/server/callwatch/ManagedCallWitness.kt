/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.Witness

/**
 * The managed-call witness of the direct capture's mode watch (BabApps #569 r4, design §1.5): is a carrier or IMS/Wi-Fi call still up
 * (`ITelecomService.isInManagedCall`; self-managed VoIP does not count), and is a call app holding a voice recorder or player? It adds no new binder
 * service; the lookups are injected so a JVM test can drive them. Every field of a [Witness] is null when it could not be read: the rules treat a
 * null as a refusal.
 *
 * **The calling package (r7, design D4).** Telecom checks the calling package against the binder caller's uid, so `com.android.shell` only matches a
 * shell host (uid 2000); INFERRED (from AOSP, not measured): a root host (uid 0) must say `root`. The uid-matched name is tried first, the other only
 * when the first was [ManagedAnswer.Refused] or [ManagedAnswer.Missing]; a [ManagedAnswer.Transport] stops the try (it says nothing about the name).
 * A name that answers is cached for the process, and dropped again when it is refused or missing later; `none` is cached only when both names were
 * refused or missing. The first witness read writes `direct witness` with the package that answered.
 *
 * **Back-offs.** A transport failure starts [TelecomBackoff] (1 s, 2 s, then every [TelecomBackoff.TELECOM_RETRY_MAX_MS]); a sample inside it reads
 * `managed = null` with `pkg=retry`. The app's uid has its own [UidBackoff], so a missing uid never delays a Telecom read.
 */
internal class ManagedCallWitness(
    private val uid: Int,
    /** `ITelecomService.isInManagedCall` with the given calling package, as a kind of answer. May throw (read as a transport failure). */
    private val managedCall: (pkg: String) -> ManagedAnswer,
    /** Active recording configurations: the client uid and the audio source; null when unreadable. */
    private val recorders: () -> List<AudioFact>?,
    /** Active playback configurations: the client uid, the usage and whether it is active; null when unreadable. */
    private val players: () -> List<AudioFact>?,
    /** The app's own uid when the recorder can learn it (its recorders and players are not a call app's); null while it cannot. */
    appUid: () -> Int? = { null },
    private val cache: PkgCache = PkgCache.PROCESS,
    private val ownUid: Int = uid,
    private val backoff: TelecomBackoff = TelecomBackoff.PROCESS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val uidBackoff = UidBackoff(appUid)

    /** One recording or playback configuration: [kind] is the audio source (recorders) or the usage (players). */
    class AudioFact(val uid: Int, val kind: Int, val active: Boolean = true)

    /** What [managed] answered and which package name got the answer (`retry` inside the Telecom back-off). */
    class ManagedRead(val value: Boolean?, val pkg: String)

    /** The package name that Telecom accepted, per process; [none] only after both names were refused or missing. */
    class PkgCache {
        @Volatile var pkg: String? = null
        @Volatile var none: Boolean = false

        companion object { val PROCESS = PkgCache() }
    }

    fun managed(): ManagedRead {
        val now = clock()
        if (!backoff.mayTry(now)) return ManagedRead(null, RETRY)
        cache.pkg?.let { name ->
            return when (val a = ask(name)) {
                is ManagedAnswer.Value -> { backoff.answered(); ManagedRead(a.value, wordOf(name)) }
                is ManagedAnswer.Transport -> { backoff.failed(now); ManagedRead(null, RETRY) }
                ManagedAnswer.Refused, ManagedAnswer.Missing -> { cache.pkg = null; ManagedRead(null, wordOf(name)) }
            }
        }
        if (cache.none) return ManagedRead(null, "none")
        val first = if (uid == 0) ROOT else SHELL
        val second = if (first == ROOT) SHELL else ROOT
        for (name in listOf(first, second)) {
            when (val a = ask(name)) {
                is ManagedAnswer.Value -> { cache.pkg = name; backoff.answered(); return ManagedRead(a.value, wordOf(name)) }
                is ManagedAnswer.Transport -> { backoff.failed(now); return ManagedRead(null, RETRY) }
                ManagedAnswer.Refused, ManagedAnswer.Missing -> Unit
            }
        }
        cache.none = true
        return ManagedRead(null, "none")
    }

    private fun ask(pkg: String): ManagedAnswer = try { managedCall(pkg) } catch (t: Throwable) { ManagedAnswer.Transport(t.javaClass.simpleName) }

    /** One sample's witness; the probes are read only when [needForeign] says a rule needs them. */
    fun read(needForeign: Boolean): Witness {
        val m = managed()
        if (!needForeign) return Witness(m.value, null, null, m.pkg, probed = false, transports = backoff.transports)
        val app = uidBackoff.uid(clock())
        return Witness(m.value, foreignCallRecorder(app), voiceCommPlayer(app), m.pkg, probed = true, appUidKnown = app != null, transports = backoff.transports)
    }

    /** A VOICE_COMMUNICATION or MIC recorder of another app (uid >= 10 000, not ours, not the app's). Null when a uid is hidden. */
    private fun foreignCallRecorder(app: Int?): Boolean? {
        // Without the app's uid its own recorder could not be told from a foreign one: fail closed, never guess.
        if (app == null) return null
        val list = recorders() ?: return null
        if (list.any { it.uid < 0 }) return null
        return list.any { it.uid >= FIRST_APP_UID && it.uid != ownUid && it.uid != app && (it.kind == SOURCE_VOICE_COMMUNICATION || it.kind == SOURCE_MIC) }
    }

    /** An active VOICE_COMMUNICATION player of another app (a system uid, Telephony or IMS, is below 10 000 and never counts). Null when a uid is hidden. */
    private fun voiceCommPlayer(app: Int?): Boolean? {
        if (app == null) return null
        val list = players() ?: return null
        if (list.any { it.uid < 0 }) return null
        return list.any { it.uid >= FIRST_APP_UID && it.uid != ownUid && it.uid != app && it.kind == USAGE_VOICE_COMMUNICATION && it.active }
    }

    companion object {
        const val SHELL = "com.android.shell"
        const val ROOT = "root"
        const val RETRY = "retry"
        const val FIRST_APP_UID = 10_000
        const val SOURCE_MIC = 1
        const val SOURCE_VOICE_COMMUNICATION = 7
        const val USAGE_VOICE_COMMUNICATION = 2

        private fun wordOf(pkg: String) = if (pkg == ROOT) "root" else "shell"

        /**
         * The real witness of the recorder process: Telecom through the binder (looked up again after each transport failure, never a value
         * captured for good), the audio service's lists through [AppStartBinderSender.AudioProbe], the app's uid through its own back-off.
         */
        fun forHost(appUid: () -> Int? = { com.baba.callvault.server.AppStartBinderSender.appUidForWatch() }): ManagedCallWitness {
            var telecom: Any? = com.baba.callvault.server.AppStartBinderSender.telecomService()
            val audio = com.baba.callvault.server.AppStartBinderSender.AudioProbe()
            return ManagedCallWitness(
                uid = android.os.Process.myUid(),
                managedCall = { pkg ->
                    val a = CarrierSignals.managedAnswer(telecom, pkg)
                    if (a is ManagedAnswer.Transport) telecom = com.baba.callvault.server.AppStartBinderSender.telecomService()
                    a
                },
                recorders = { audio.recordingFacts() },
                players = { audio.playbackFacts() },
                appUid = appUid,
            )
        }
    }
}

/**
 * The Telecom back-off of the witness (design D4), one per process: after a transport failure no Telecom call for 1 s, then 2 s, then every
 * [TELECOM_RETRY_MAX_MS] until a value comes back. Telecom never answering costs at most one call per 4 s (900 an hour), only while it fails.
 * Read and written by the watch thread only; the fields are volatile so a new session's thread sees the last one's state.
 */
internal class TelecomBackoff {
    @Volatile private var failures = 0
    @Volatile private var nextTryMs = 0L

    /** Transport failures in this process, for the witness line's `transport=`. */
    @Volatile var transports = 0
        private set

    fun mayTry(nowMs: Long): Boolean = failures == 0 || nowMs >= nextTryMs

    fun failed(nowMs: Long) {
        failures++
        transports++
        nextTryMs = nowMs + stepMs(failures)
    }

    fun answered() { failures = 0 }

    companion object {
        const val TELECOM_RETRY_MAX_MS = 4_000L
        private const val FIRST_STEP_MS = 1_000L
        val PROCESS = TelecomBackoff()

        /** 1 s after the first failure, 2 s after the second, then [TELECOM_RETRY_MAX_MS]. */
        fun stepMs(failures: Int): Long = minOf(FIRST_STEP_MS shl (failures - 1).coerceIn(0, 3), TELECOM_RETRY_MAX_MS)
    }
}

/**
 * The app uid's own back-off (design D4): while the lookup answers null it is asked again after 1, 2, 4 ... [UID_RETRY_MAX_MS]; once it answers,
 * the uid is kept for the session. A lookup that throws counts as null.
 */
internal class UidBackoff(private val lookup: () -> Int?) {
    @Volatile private var known: Int? = null
    @Volatile private var misses = 0
    @Volatile private var nextTryMs = 0L

    /** Lookups made so far (for tests and the rate arithmetic). */
    @Volatile var lookups = 0
        private set

    fun uid(nowMs: Long): Int? {
        known?.let { return it }
        if (misses > 0 && nowMs < nextTryMs) return null
        lookups++
        val v = try { lookup() } catch (t: Throwable) { null }
        if (v != null) { known = v; return v }
        misses++
        nextTryMs = nowMs + minOf(FIRST_STEP_MS shl (misses - 1).coerceIn(0, 6), UID_RETRY_MAX_MS)
        return null
    }

    companion object {
        const val UID_RETRY_MAX_MS = 60_000L
        private const val FIRST_STEP_MS = 1_000L
    }
}
