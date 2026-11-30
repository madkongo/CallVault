/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.pm.PackageManager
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
 * After an update the old daemon's APK path is gone but the certificate is readable and equal, so it still delivers and the app judges it
 * (STALE_APK). A failed read is never "foreign": it delivers on the APK-presence proof, or holds.
 */
internal object DeliveryPackageCheck {

    enum class Why { WRONG_KEY, CANNOT_PROVE, ANOTHER_PACKAGE }

    data class Decision(val deliver: Boolean, val why: Why? = null, val learnedAppId: Int? = null)

    /** What was read of the provider's owner: null package = unreadable; null signers = unreadable. */
    data class Receiver(val packageName: String?, val signerHashes: List<String>?, val appId: Int?)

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
 * The recorder's reads for [DeliveryPackageCheck]: the provider's package, its signers and the daemon's own APK, through the system
 * context's PackageManager, each bounded (1 s) on the shared worker. Installed once by [RecorderServer.main] with the APK path.
 */
internal object DeliveryGuard {
    private const val READ_BOUND_MS = 1_000L

    @Volatile
    private var apkPath: String? = null

    /** Told the app id of a provider proven ours, so [RecorderClientPolicy] knows it before the first call (W3-G13 §3.2 step 1). */
    @Volatile
    var onAppId: ((Int) -> Unit)? = null

    fun install(apk: String) {
        apkPath = apk
    }

    /** True when the delivery to [authority] may go ahead; a refusal or a hold is counted for `security_last` and said in the recorder's log. */
    fun mayDeliver(authority: String): Boolean {
        val pm = SystemContextProvider.get()?.packageManager
        val receiver = if (pm == null) DeliveryPackageCheck.Receiver(null, null, null) else readReceiver(pm, authority)
        val apk = apkPath
        val apkExists = apk?.let { runCatching { java.nio.file.Files.exists(java.nio.file.Paths.get(it)) }.getOrNull() }
        val expected = DaemonTrust.current.certHash
        val archive = if (expected == null && pm != null && apk != null && receiver.signerHashes != null) archiveCert(pm, apk) else null
        val decision = DeliveryPackageCheck.decide(receiver, com.baba.callvault.BuildConfig.APPLICATION_ID, expected, apkExists, archive)
        decision.learnedAppId?.let { id -> runCatching { onAppId?.invoke(id) } }
        when (decision.why) {
            null -> Unit
            DeliveryPackageCheck.Why.CANNOT_PROVE -> {
                SecurityLast.noteDeliveryHeld()
                AppLogger.w(TAG, "delivery held: the receiver cannot be proven")
            }
            DeliveryPackageCheck.Why.WRONG_KEY -> {
                SecurityLast.noteRefusedDelivery()
                AppLogger.w(TAG, "delivery refused: wrong signing key")
            }
            DeliveryPackageCheck.Why.ANOTHER_PACKAGE -> {
                SecurityLast.noteRefusedDelivery()
                AppLogger.w(TAG, "delivery refused: another package")
            }
        }
        return decision.deliver
    }

    private fun readReceiver(pm: PackageManager, authority: String): DeliveryPackageCheck.Receiver {
        val info = RecorderClientPolicy.bounded(READ_BOUND_MS) { pm.resolveContentProvider(authority, 0) }
        val pkg = info?.packageName
        val appId = info?.applicationInfo?.uid?.rem(RecorderClientPolicy.PER_USER)
        if (pkg == null) return DeliveryPackageCheck.Receiver(null, null, null)
        val signers = RecorderClientPolicy.bounded(READ_BOUND_MS) {
            val signing = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
            SigningCert.hashesOf(signing?.apkContentsSigners?.map { it.toByteArray() })
        }
        return DeliveryPackageCheck.Receiver(pkg, signers, appId)
    }

    private fun archiveCert(pm: PackageManager, apk: String): String? = RecorderClientPolicy.bounded(READ_BOUND_MS) {
        val signing = pm.getPackageArchiveInfo(apk, PackageManager.GET_SIGNING_CERTIFICATES)?.signingInfo
        SigningCert.hashesOf(signing?.apkContentsSigners?.map { it.toByteArray() }).firstOrNull()
    }

    private const val TAG = "CV:RecorderServer"
}
