/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Who may call the recorder (W3-G13 §3.2, §16.2, §17.4). The recorder is one binder in a shell or root process; before this, any caller that
 * could reach it was served. Now only OUR app answers, decided by identity the platform attests (the caller's uid, and the packages that uid owns):
 *
 * | app id | caller uid | result |
 * |---|---|---|
 * | known | root | dispatch |
 * | known | its app id (`uid % 100_000`, the same in every user and work profile) | dispatch |
 * | known | anything else | refuse: [Decision.NOT_CALLVAULT] |
 * | unknown | root | dispatch |
 * | unknown | owns our package | dispatch, and the app id is learned |
 * | unknown | owns other packages only | refuse: [Decision.NOT_CALLVAULT] (proof: cached) |
 * | unknown | unreadable (null, empty, throws, answered within the bound) | dispatch, said once; NOT cached |
 * | unknown | no answer within [READ_BOUND_MS] | refuse: [Decision.TIMED_OUT] (a stop is dispatched instead: `servesOnTimeout`); the read keeps running and caches its proof when it lands |
 * | unknown | a second call while that uid's read is running | waits on the same read (one read per uid in flight) |
 *
 * "Closed on unknown" is a refusal and needs proof that the caller is foreign: an unreadable answer serves our own app (never refuses it).
 * Only proofs are cached, per uid, for the life of this recorder process.
 */
internal class RecorderClientPolicy(
    private val applicationId: String,
    private val packagesForUid: (Int) -> Array<String>?,
    private val executor: () -> ExecutorService = ::defaultExecutor,
    private val readBoundMs: Long = READ_BOUND_MS,
) {
    enum class Decision { DISPATCH, NOT_CALLVAULT, TIMED_OUT }

    @Volatile
    var knownAppId: Int? = null
        private set

    /** Per uid, a PROOF: true = owns our package, false = readable and does not. */
    private val proofs = ConcurrentHashMap<Int, Boolean>()

    /** The read in flight per uid: a second call of the same uid waits on it instead of queueing another, so a foreign caller cannot fill the worker. */
    private val pending = ConcurrentHashMap<Int, java.util.concurrent.Future<Boolean?>>()

    /** Said once: an unreadable answer served the caller. */
    @Volatile
    var unreadableAllowed: Boolean = false
        private set

    fun learn(appId: Int) {
        if (appId >= 0 && knownAppId == null) knownAppId = appId
    }

    fun decide(callingUid: Int, servesOnTimeout: Boolean = false): Decision {
        if (callingUid == ROOT_UID) return Decision.DISPATCH
        knownAppId?.let { return if (callingUid % PER_USER == it) Decision.DISPATCH else Decision.NOT_CALLVAULT }
        proofs[callingUid]?.let { return fromProof(callingUid, it) }
        val task = pending.computeIfAbsent(callingUid) { uid -> executor().submit<Boolean?> { try { read(uid) } finally { pending.remove(uid) } } }
        val proof = try {
            task.get(readBoundMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // A stop is served: refusing it would leave the mic recording after the call, and a stop only ever ends a recording.
            return if (servesOnTimeout) Decision.DISPATCH else Decision.TIMED_OUT
        } catch (_: Exception) {
            null
        }
        if (proof == null) {
            unreadableAllowed = true
            return Decision.DISPATCH
        }
        return fromProof(callingUid, proof)
    }

    /** True when the uid's packages were read and hold ours; false when read and not; null when unreadable. Caches only a proof. */
    private fun read(uid: Int): Boolean? {
        val packages = runCatching { packagesForUid(uid) }.getOrNull()
        if (packages.isNullOrEmpty()) return null
        val ours = packages.contains(applicationId)
        proofs[uid] = ours
        return ours
    }

    private fun fromProof(uid: Int, ours: Boolean): Decision {
        if (!ours) return Decision.NOT_CALLVAULT
        learn(uid % PER_USER)
        return Decision.DISPATCH
    }

    companion object {
        const val ROOT_UID = 0
        const val PER_USER = 100_000

        /** The bound on one package read; the bring-up pre-probe warms it before any capture start. */
        const val READ_BOUND_MS = 1_000L

        const val REFUSED_MESSAGE = "recorder refused: caller is not CallVault"
        const val TIMED_OUT_MESSAGE = "recorder refused: identity check timed out"

        private fun defaultExecutor(): ExecutorService = shared

        /** One read on the identity worker, bounded; null on a timeout or a throw (unknown, never "no"). The delivery check has its own worker ([DeliveryReadWorker]). */
        fun <T : Any> bounded(ms: Long, block: () -> T?): T? = try {
            shared.submit<T?> { block() }.get(ms, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            null
        }

        private val shared: ExecutorService by lazy {
            Executors.newSingleThreadExecutor { r -> Thread(r, "cv-identity-read").apply { isDaemon = true } }
        }
    }
}

/** A binder code the policy covers: the AIDL methods only. System codes (interface, dump, shell command) pass as before. */
internal object RecorderTransactionRange {
    fun isAidl(code: Int): Boolean = code in android.os.IBinder.FIRST_CALL_TRANSACTION..android.os.IBinder.LAST_CALL_TRANSACTION
}
