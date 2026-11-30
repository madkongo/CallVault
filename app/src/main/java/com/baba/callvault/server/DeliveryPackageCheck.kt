/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.AppLogger

/**
 * W3-G13 §3.3: before the recorder hands a binder, a capture or a log line to the app's provider, it checks WHO owns the provider: our
 * package, signed by our key. The package name alone is free to anyone after an uninstall.
 *
 * | receiving package | signers | decision |
 * |---|---|---|
 * | ours | a signer equals the launch's certificate hash | deliver |
 * | ours | readable, none equals it | refuse [Why.WRONG_KEY] (a re-signed install of our name) |
 * | ours | readable; no hash was passed; the APK at the daemon's path is readable | the signer must equal that APK's certificate, else refuse [Why.WRONG_KEY] |
 * | ours | unreadable (or no hash and the archive unreadable) | deliver only while the daemon's own APK still exists, else hold [Why.CANNOT_PROVE] |
 * | another package | any | refuse [Why.ANOTHER_PACKAGE] |
 * | unreadable | any | as "ours, unreadable" |
 *
 * The archive read (row 3) needs a Context-bound PackageManager, which the standalone and root recorders never build (an ActivityThread makes them claim
 * package "android" and breaks their audio attribution, round 1 finding 1). The Shizuku host HAS a Context (Shizuku builds it, not an ActivityThread), so it
 * passes an archive reader to [DeliveryGuard.install] and keeps the signer pin (repair round 2, finding 1). DECIDED DEVIATION: a standalone or root launch that
 * passed no certificate (NO_CERT) has no hash and no reader, so it falls to row 4, the APK-presence rule; such a delivery compared no signer and is never
 * remembered as a proof.
 *
 * After an update the old daemon's APK path is gone but the certificate is readable and equal, so it still delivers and the app judges it
 * (STALE_APK). A failed read is never "foreign": it delivers on the APK-presence proof, or holds.
 */
internal object DeliveryPackageCheck {

    enum class Why { WRONG_KEY, CANNOT_PROVE, ANOTHER_PACKAGE }

    data class Decision(val deliver: Boolean, val why: Why? = null, val learnedAppId: Int? = null)

    /** What was read of the provider's owner: null package = unreadable; null signers = unreadable; [archiveCert] is the daemon's own APK's certificate, when a reader exists. */
    data class Receiver(val packageName: String?, val signerHashes: List<String>?, val appId: Int?, val archiveCert: String? = null)

    fun decide(
        receiver: Receiver,
        applicationId: String,
        expectedCert: String?,
        daemonApkExists: Boolean?,
        archiveCert: String?,
    ): Decision {
        val pkg = receiver.packageName
        if (pkg != null && pkg != applicationId) return Decision(false, Why.ANOTHER_PACKAGE)
        val signers = receiver.signerHashes?.takeIf { it.isNotEmpty() }
        val appId = if (pkg != null) receiver.appId else null
        if (pkg != null && signers != null) {
            if (expectedCert != null) {
                return if (expectedCert in signers) Decision(true, learnedAppId = appId) else Decision(false, Why.WRONG_KEY)
            }
            if (archiveCert != null) {
                return if (archiveCert in signers) Decision(true, learnedAppId = appId) else Decision(false, Why.WRONG_KEY)
            }
        }
        // Unreadable somewhere: the daemon's own APK still being there means this install launched it and still owns the authority.
        return if (daemonApkExists == true) Decision(true, learnedAppId = appId) else Decision(false, Why.CANNOT_PROVE)
    }
}

/**
 * The recorder's reads for [DeliveryPackageCheck] (W3-G13 §3.3), through [PackageReads]: the provider's owner, its package's signers and the daemon's own
 * APK. Round 1, finding 4:
 *
 * - **Own worker.** The reads run on their own single worker, not the one the per-caller identity reads use, so a hung package read here can never make
 *   an AIDL caller's identity read time out (and the reverse).
 * - **One overall budget** ([BUDGET_MS]) on the whole decision. A read that does not finish in it is "unreadable", which the table already handles: deliver
 *   while the daemon's own APK exists, else hold. A mid-call handoff therefore never waits longer than the budget.
 * - **A proof is remembered** per authority for [PROOF_TTL_MS]: only the first delivery of a daemon pays for the reads, every later one (a handoff, a Wi-Fi
 *   line, a touch) answers at once. Only a positive answer is cached; a refusal or a hold is read again each time. The lifetime is bounded so a package
 *   replaced under a long-lived recorder is looked at again.
 */
internal class DeliveryChecker(
    private val reads: PackageReads,
    private val applicationId: String,
    private val apkPath: () -> String?,
    private val expectedCert: () -> String?,
    private val apkExists: (String) -> Boolean? = { path -> runCatching { java.nio.file.Files.exists(java.nio.file.Paths.get(path)) }.getOrNull() },
    private val bounded: (Long, () -> DeliveryPackageCheck.Receiver) -> DeliveryPackageCheck.Receiver? = DeliveryReadWorker::bounded,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val budgetMs: Long = BUDGET_MS,
    /** The certificate hash of the APK at the given path, or null when this host cannot read an archive (standalone, root). */
    private val archiveCert: (String) -> String? = { null },
) {
    private val proofs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** What was decided, and the app id learned from a delivery proven ours. */
    fun check(authority: String): DeliveryPackageCheck.Decision {
        val provedAt = proofs[authority]
        if (provedAt != null && nowMs() - provedAt in 0..PROOF_TTL_MS) return DeliveryPackageCheck.Decision(true)
        val receiver = bounded(budgetMs) { readReceiver(authority) } ?: DeliveryPackageCheck.Receiver(null, null, null)
        val apk = apkPath()
        val decision = DeliveryPackageCheck.decide(
            receiver, applicationId, expectedCert(), apk?.let(apkExists), archiveCert = receiver.archiveCert,
        )
        // A proof is remembered only when a signer was actually compared: a delivery on the APK-presence rule alone proved nothing about the key.
        val compared = receiver.signerHashes != null && (expectedCert() != null || receiver.archiveCert != null)
        if (decision.deliver && receiver.packageName != null && compared) proofs[authority] = nowMs() else proofs.remove(authority)
        return decision
    }

    private fun readReceiver(authority: String): DeliveryPackageCheck.Receiver {
        val owner = reads.providerOwner(authority) ?: return DeliveryPackageCheck.Receiver(null, null, null)
        val signers = reads.signerHashes(owner.packageName)
        val archive = if (expectedCert() == null) apkPath()?.let { runCatching { archiveCert(it) }.getOrNull() } else null
        return DeliveryPackageCheck.Receiver(owner.packageName, signers, owner.uid % RecorderClientPolicy.PER_USER, archive)
    }

    companion object {
        const val BUDGET_MS = 1_500L
        const val PROOF_TTL_MS = 5L * 60 * 1000
    }
}

/** The delivery reads' own worker (W3-G13 round 1, finding 4): never shared with the identity reads of [RecorderClientPolicy]. */
internal object DeliveryReadWorker {
    private val worker: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "cv-delivery-read").apply { isDaemon = true } }
    }

    fun <T : Any> bounded(ms: Long, block: () -> T): T? = try {
        worker.submit<T> { block() }.get(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
        null
    }
}

/** Installed once by [RecorderServer.main] (and the Shizuku host) with the APK path. Said in the recorder's log; counted for `security_last`. */
internal object DeliveryGuard {
    @Volatile
    private var apkPath: String? = null

    @Volatile
    private var checker: DeliveryChecker? = null

    /** Told the app id of a provider proven ours, so [RecorderClientPolicy] knows it before the first call (W3-G13 §3.2 step 1). */
    @Volatile
    var onAppId: ((Int) -> Unit)? = null

    /** Told the cause of a held or refused delivery. Set by [RecorderServer.main] only (the launcher reads it back); the Shizuku host has no launcher. */
    @Volatile
    var onHeld: ((HeldCause.Word) -> Unit)? = null

    @Volatile
    private var archiveCert: (String) -> String? = { null }

    /** [archiveCert]: the Shizuku host's reader of an APK's certificate (it has a Context); the standalone and root recorders have none. */
    fun install(apk: String, archiveCert: (String) -> String? = { null }) {
        apkPath = apk
        this.archiveCert = archiveCert
        checker = newChecker()
    }

    private fun newChecker() =
        DeliveryChecker(SystemPackageReads, com.baba.callvault.BuildConfig.APPLICATION_ID, { apkPath }, { DaemonTrust.current.certHash }, archiveCert = archiveCert)

    /** True when the delivery to [authority] may go ahead; a refusal or a hold is counted for `security_last` and said in the recorder's log. */
    fun mayDeliver(authority: String): Boolean {
        val check = checker ?: newChecker().also { checker = it }
        return apply(check.check(authority))
    }

    /** Counts, says and leaves the cause word for [decision] (see [HeldCause]); returns whether the delivery may go ahead. */
    internal fun apply(decision: DeliveryPackageCheck.Decision): Boolean {
        decision.learnedAppId?.let { id -> runCatching { onAppId?.invoke(id) } }
        when (decision.why) {
            null -> Unit
            DeliveryPackageCheck.Why.CANNOT_PROVE -> {
                SecurityLast.noteDeliveryHeld()
                AppLogger.w(TAG, "delivery held: the receiver cannot be proven")
                runCatching { onHeld?.invoke(HeldCause.Word.CANNOT_PROVE) }
            }
            DeliveryPackageCheck.Why.WRONG_KEY -> {
                SecurityLast.noteRefusedDelivery()
                AppLogger.w(TAG, "delivery refused: wrong signing key")
                runCatching { onHeld?.invoke(HeldCause.Word.WRONG_KEY) }
            }
            DeliveryPackageCheck.Why.ANOTHER_PACKAGE -> {
                SecurityLast.noteRefusedDelivery()
                AppLogger.w(TAG, "delivery refused: another package")
                runCatching { onHeld?.invoke(HeldCause.Word.ANOTHER_PACKAGE) }
            }
        }
        return decision.deliver
    }

    internal fun forgetForTest() {
        apkPath = null; checker = null; onAppId = null; onHeld = null; archiveCert = { null }
    }

    internal fun isInstalledForTest(): Boolean = apkPath != null || checker != null || onAppId != null || onHeld != null

    private const val TAG = "CV:RecorderServer"
}
