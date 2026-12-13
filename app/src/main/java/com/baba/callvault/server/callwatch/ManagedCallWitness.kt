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
 * **The calling package.** Telecom checks the calling package against the binder caller's uid, so `com.android.shell` only matches a shell host
 * (uid 2000); INFERRED (from AOSP, not measured): a root host (uid 0) must say `root`. The uid-matched name is tried first, the other once on a
 * SecurityException or a null, and the winner is cached for the process; if neither answers, `none` is cached and the witness reads null with no more
 * retries. The first witness read writes `direct witness` with the package that answered, so the device run shows which one was accepted.
 */
internal class ManagedCallWitness(
    private val uid: Int,
    /** `ITelecomService.isInManagedCall` with the given calling package; null when absent, refused or unreadable. May throw. */
    private val managedCall: (pkg: String) -> Boolean?,
    /** Active recording configurations: the client uid and the audio source; null when unreadable. */
    private val recorders: () -> List<AudioFact>?,
    /** Active playback configurations: the client uid, the usage and whether it is active; null when unreadable. */
    private val players: () -> List<AudioFact>?,
    /** The app's own uid when the recorder knows it (its recorders and players are not a call app's); null when it does not. */
    private val appUid: Int? = null,
    private val cache: PkgCache = PkgCache.PROCESS,
    private val ownUid: Int = uid,
) {
    /** One recording or playback configuration: [kind] is the audio source (recorders) or the usage (players). */
    class AudioFact(val uid: Int, val kind: Int, val active: Boolean = true)

    /** What [managed] answered and which package name got the answer. */
    class ManagedRead(val value: Boolean?, val pkg: String)

    /** The package name that Telecom accepted, once per process (never retried when none did). */
    class PkgCache {
        @Volatile var pkg: String? = null
        @Volatile var none: Boolean = false

        companion object { val PROCESS = PkgCache() }
    }

    fun managed(): ManagedRead {
        cache.pkg?.let { return ManagedRead(callOrNull(it), wordOf(it)) }
        if (cache.none) return ManagedRead(null, "none")
        val first = if (uid == 0) ROOT else SHELL
        val second = if (first == ROOT) SHELL else ROOT
        for (name in listOf(first, second)) {
            val v = callOrNull(name)
            if (v != null) { cache.pkg = name; return ManagedRead(v, wordOf(name)) }
        }
        cache.none = true
        return ManagedRead(null, "none")
    }

    private fun callOrNull(pkg: String): Boolean? = try { managedCall(pkg) } catch (e: Exception) { null }

    /** One sample's witness; the probes are read only when [needForeign] says a rule needs them. */
    fun read(needForeign: Boolean): Witness {
        val m = managed()
        if (!needForeign) return Witness(m.value, null, null, m.pkg, probed = false)
        return Witness(m.value, foreignCallRecorder(), voiceCommPlayer(), m.pkg, probed = true, appUidKnown = appUid != null)
    }

    /** A VOICE_COMMUNICATION or MIC recorder of another app (uid >= 10 000, not ours, not the app's). Null when a uid is hidden. */
    private fun foreignCallRecorder(): Boolean? {
        // Without the app's uid its own recorder could not be told from a foreign one: fail closed, never guess.
        val app = appUid ?: return null
        val list = recorders() ?: return null
        if (list.any { it.uid < 0 }) return null
        return list.any { it.uid >= FIRST_APP_UID && it.uid != ownUid && it.uid != app && (it.kind == SOURCE_VOICE_COMMUNICATION || it.kind == SOURCE_MIC) }
    }

    /** An active VOICE_COMMUNICATION player of another app (a system uid, Telephony or IMS, is below 10 000 and never counts). Null when a uid is hidden. */
    private fun voiceCommPlayer(): Boolean? {
        val app = appUid ?: return null
        val list = players() ?: return null
        if (list.any { it.uid < 0 }) return null
        return list.any { it.uid >= FIRST_APP_UID && it.uid != ownUid && it.uid != app && it.kind == USAGE_VOICE_COMMUNICATION && it.active }
    }

    companion object {
        const val SHELL = "com.android.shell"
        const val ROOT = "root"
        const val FIRST_APP_UID = 10_000
        const val SOURCE_MIC = 1
        const val SOURCE_VOICE_COMMUNICATION = 7
        const val USAGE_VOICE_COMMUNICATION = 2

        private fun wordOf(pkg: String) = if (pkg == ROOT) "root" else "shell"

        /** The real witness of the recorder process: Telecom through the binder, the audio service's lists through [AppStartBinderSender.AudioProbe]. */
        fun forHost(appUid: Int? = com.baba.callvault.server.AppStartBinderSender.appUidForWatch()): ManagedCallWitness {
            val telecom = com.baba.callvault.server.AppStartBinderSender.telecomService()
            val audio = com.baba.callvault.server.AppStartBinderSender.AudioProbe()
            return ManagedCallWitness(
                uid = android.os.Process.myUid(),
                managedCall = { pkg -> CarrierSignals.managedUp(telecom, pkg) },
                recorders = { audio.recordingFacts() },
                players = { audio.playbackFacts() },
                appUid = appUid,
            )
        }
    }
}
