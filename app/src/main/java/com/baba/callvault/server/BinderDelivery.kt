/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.baba.callvault.utils.AppLogger

/**
 * CallVault Plan 5 — PRODUCTION binder delivery from the privileged shell-uid daemon to the app's
 * exported [RecorderBinderProvider].
 *
 * Ported VERBATIM (logic-identical) from the proven spike, which itself mirrors Shizuku:
 *   persistserver/BinderDebugDaemon.deliverBinderToApp / deliverViaActivityManager / callProvider /
 *   buildAttributionSource / deliverViaSystemContext.
 *
 * Mechanism (mirrored from Shizuku):
 *   PRIMARY  — RikkaApps/Shizuku — server/.../ShizukuService.java `sendBinderToUserApp(...)`:
 *                holder = ActivityManagerApis.getContentProviderExternal(name, userId, token=null, tag);
 *                IContentProviderUtils.callCompat(holder.provider, null, name, "sendBinder", null, extra);
 *                finally ActivityManagerApis.removeContentProviderExternal(name, token);
 *              The IContentProvider.call version matrix is mirrored from
 *              RikkaApps/Shizuku — starter/.../IContentProviderCompat.java (SDK 31+ AttributionSource).
 *   FALLBACK — ActivityThread.systemMain().getSystemContext().getContentResolver()
 *                .call(Uri "content://<authority>", "sendBinder", null, bundle).
 * Everything hidden-API is reached by REFLECTION so this compiles against the public SDK.
 */
internal object BinderDelivery {

    private const val TAG = "CV:RecorderServer"

    /** Mirrors ShizukuProvider.METHOD_SEND_BINDER. */
    private const val METHOD_SEND_BINDER = "sendBinder"

    /** Delivery of a handed-off capture (IAudioRecord binder + cblk fd). */
    private const val METHOD_SEND_HANDOFF = "sendHandoff"

    /** Single user (user 0) on this device; mirrors Shizuku passing the resolved userId. */
    private const val USER_0 = 0

    /**
     * Delivers [binder] to the app's provider at [authority]. Tries the Shizuku
     * [getContentProviderExternal] path first (the proven non-app->app provider mechanism), then the
     * system-context ContentResolver fallback. Safe to call repeatedly (re-delivery is harmless).
     *
     * @return true if either path got a non-null reply Bundle from the provider's `call`.
     */
    fun deliverBinderToApp(binder: IBinder, authority: String, successorNonce: String? = null): Boolean =
        deliver(authority, METHOD_SEND_BINDER, Bundle().apply {
            putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(binder))
            if (successorNonce != null) putString(RecorderBinderProvider.EXTRA_RESPAWN_NONCE, successorNonce)
            putTrustExtras()
        })

    /**
     * A successor's delivery (GitHub #92): true only when the app answered that it took this recorder. Anything else
     * (refused, no answer) means the successor must exit.
     */
    fun deliverSuccessorBinder(binder: IBinder, authority: String, nonce: String, hostApk: String? = null): Boolean =
        deliverSuccessorResult(binder, authority, nonce, hostApk) == DeliveryResult.ACCEPTED

    /**
     * [deliverSuccessorBinder] with a three-way answer (G04-D2 §2.10): a held delivery guard (nothing was sent) is told apart from a
     * transport that failed (no reply on either path), which only the hand-over's stay rule reads.
     */
    fun deliverSuccessorResult(binder: IBinder, authority: String, nonce: String, hostApk: String? = null): DeliveryResult {
        if (!DeliveryGuard.mayDeliver(authority)) return DeliveryResults.classify(guardAllows = false, replyAccepted = null)
        val reply = call(authority, METHOD_SEND_BINDER, Bundle().apply {
            putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(binder))
            putString(RecorderBinderProvider.EXTRA_RESPAWN_NONCE, nonce)
            // Both kinds say which apk this successor runs: a HANDOVER arrival is accepted only when it is present and the installed one.
            hostApk?.let { putString(RecorderBinderProvider.EXTRA_HOST_APK, it) }
            putTrustExtras()
        })
        return DeliveryResults.classify(guardAllows = true, replyAccepted = reply?.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, false))
    }

    /**
     * Sends the binder again because the app's process started. Marked, so the app takes it only when it is the right
     * recorder (see [DaemonReuse.judgeRedelivery]); the APK path says which build this daemon runs.
     */
    fun redeliverBinderToApp(binder: IBinder, authority: String, hostApk: String): Boolean =
        deliver(authority, METHOD_SEND_BINDER, Bundle().apply {
            putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(binder))
            putBoolean(RecorderBinderProvider.EXTRA_REDELIVERY, true)
            putString(RecorderBinderProvider.EXTRA_HOST_APK, hostApk)
            putTrustExtras()
        })

    /**
     * W3-G13 §3.1, §17.2: the install secret this recorder was launched with, and its own process start time (the fallback record's
     * second proof), on every sendBinder. A recorder launched without a secret (the fallback) sends none: the app then judges it by
     * the launch-pid record. The secret is never logged here or anywhere else.
     */
    private fun Bundle.putTrustExtras() {
        val launch = DaemonTrust.current
        launch.secret?.let { putString(RecorderBinderProvider.EXTRA_INSTALL_SECRET, it) }
        DaemonTrust.ownStartTicks()?.let { putLong(RecorderBinderProvider.EXTRA_START_TICKS, it) }
    }

    /** What the app said about a handed-over capture (sweep M4). */
    enum class HandoffReply {
        /** The app took it: it drains the capture. Also a reply with no flag (an app from before M4), which is today's reading. */
        ACCEPTED,

        /** The app answered that it did NOT take it (no pending target, a duplicate, a rejected re-arm, a failed open). */
        REFUSED,

        /** No reply reached us: whether the app holds it is unknown, so nothing is released on it. */
        UNKNOWN,
    }

    /** How a reply Bundle reads: a missing flag is an older app, which took every delivery it did not log as ignored. */
    fun handoffReplyOf(reply: Bundle?): HandoffReply = when {
        reply == null -> HandoffReply.UNKNOWN
        !reply.containsKey(RecorderBinderProvider.EXTRA_ACCEPTED) -> HandoffReply.ACCEPTED
        reply.getBoolean(RecorderBinderProvider.EXTRA_ACCEPTED, true) -> HandoffReply.ACCEPTED
        else -> HandoffReply.REFUSED
    }

    /** Delivers the extracted IAudioRecord [binder] + [cblkFd] + ring [frameCount] + capture format; the app's answer (M4). */
    fun deliverHandoffToApp(
        binder: IBinder, authority: String, cblkFd: android.os.ParcelFileDescriptor?,
        frameCount: Int, sampleRate: Int, channelCount: Int, attempt: IBinder? = null,
    ): HandoffReply =
        handoffReplyOf(call(authority, METHOD_SEND_HANDOFF, Bundle().apply {
            putParcelable(RecorderBinderProvider.EXTRA_BINDER, BinderContainer(binder))
            if (attempt != null) putBinder("attempt", attempt)
            if (cblkFd != null) putParcelable(RecorderBinderProvider.EXTRA_CBLK_FD, cblkFd)
            putInt(RecorderBinderProvider.EXTRA_FRAME_COUNT, frameCount)
            putInt(RecorderBinderProvider.EXTRA_SAMPLE_RATE, sampleRate)
            putInt(RecorderBinderProvider.EXTRA_CHANNELS, channelCount)
        }))

    fun reportRelease(report: com.baba.callvault.services.recording.handoff.RearmReport, proven: Boolean) {
        call(RecorderBinderProvider.AUTHORITY, RecorderBinderProvider.METHOD_REARM_RELEASE, Bundle().apply {
            putBinder("attempt", report.token)
            putBoolean("delivered", report.deliveryAttempted)
            putBoolean("refused", report.reply == HandoffReply.REFUSED)
            putBoolean("oldReleased", report.oldReleased)
            putBoolean("replacementReleased", report.replacementReleased)
            putBoolean("proven", proven)
        })
    }

    /**
     * Hands the Wi-Fi watch's lines ([WifiJoinEvent], encoded) to the app's always-on log (review N15). Starts the
     * app's process when it is not running, as every delivery here does. True when the app took them.
     */
    fun deliverWifiJoinEventsToApp(authority: String, events: Array<String>): Boolean =
        deliver(authority, RecorderBinderProvider.METHOD_WIFI_JOIN_EVENTS, Bundle().apply {
            putStringArray(RecorderBinderProvider.EXTRA_WIFI_JOIN_EVENTS, events)
        })

    /**
     * Asks the app, right before an approval, whether Shizuku mode's Wi-Fi approval is still wanted (review N15).
     * The app's reply ([ApprovalConfigBundle]), or null when the app could not be reached.
     */
    fun askWifiJoinApprovalConfig(authority: String): Bundle? =
        call(authority, RecorderBinderProvider.METHOD_WIFI_JOIN_APPROVAL_CONFIG, Bundle())

    /**
     * The app's provider binder from the latest delivery through the activity manager. It lives in the app's process,
     * so its death is the death of that process ([AppStartBinderSender] watches it).
     */
    @Volatile
    var lastProviderBinder: IBinder? = null
        private set

    /** Told of the provider binder on every delivery, so a watcher can re-link after the app restarted. */
    @Volatile
    var onProviderBinder: ((IBinder) -> Unit)? = null

    /**
     * Reaches the app's provider through the activity manager WITHOUT a `call`: learns the provider binder (and starts the app's
     * process when the package is not stopped) and lets go (W3-G05 §4.1). The Shizuku host's wake step and watch link. True when a
     * provider binder was obtained.
     */
    fun touchProvider(authority: String): Boolean = try {
        if (!DeliveryGuard.mayDeliver(authority)) false else viaExternalProvider(authority) { provider -> (provider as? android.os.IInterface)?.asBinder() != null }
    } catch (t: Throwable) {
        AppLogger.w(TAG, "touching the app's provider failed: ${t.message}")
        false
    }

    /** True when the provider replied. That is not "the app took it": the app may refuse a hand-over (see DaemonReuse.judgeRedelivery). */
    private fun deliver(authority: String, method: String, bundle: Bundle): Boolean = call(authority, method, bundle) != null

    /** The provider's reply to [method], or null when neither path reached it. */
    private fun call(authority: String, method: String, bundle: Bundle): Bundle? {
        // W3-G13 §3.3: only a provider owned by our package, signed by our key, is ever called.
        if (!DeliveryGuard.mayDeliver(authority)) return null
        // G13-A PIN-3 (debug builds only, no effect in release): `binder_path2` forces the system-context path below.
        val forcePath2 = DebugFaults.current().has(DebugFaults.Fault.BINDER_PATH2)
        AppLogger.i(TAG, "Delivering ($method): trying getContentProviderExternal path (authority=$authority) forcePath2=$forcePath2")
        val viaAm = if (forcePath2) null else runCatching { deliverViaActivityManager(authority, bundle, method) }
            .onFailure { AppLogger.w(TAG, "getContentProviderExternal path failed: ${it.message}", it) }
            .getOrNull()
        if (viaAm != null) {
            AppLogger.i(TAG, "Delivered ($method) via getContentProviderExternal")
            return viaAm
        }

        AppLogger.i(TAG, "Falling back to system-context ContentResolver path")
        val viaContext = runCatching { deliverViaSystemContext(authority, bundle, method) }
            .onFailure { AppLogger.e(TAG, "system-context path failed: ${it.message}", it) }
            .getOrNull()
        if (viaContext != null) {
            AppLogger.w(TAG, "Delivered ($method) via the system-context fallback: the app's provider binder is not watched, so a later death of the app will not be answered")
        }
        return viaContext
    }

    /**
     * PRIMARY delivery — mirrors `ShizukuService.sendBinderToUserApp`. All hidden APIs via reflection:
     *  1. IActivityManager am = ActivityManager.getService()
     *  2. holder = am.getContentProviderExternal(authority, userId, /*token*/ null, /*tag*/ authority)
     *  3. IContentProvider provider = holder.provider
     *  4. provider.call(<attribution per SDK>, authority, "sendBinder", null, bundle)
     *  5. finally am.removeContentProviderExternal(authority, /*token*/ null)
     */
    private fun deliverViaActivityManager(authority: String, bundle: Bundle, method: String): Bundle? =
        viaExternalProvider(authority) { provider ->
            // 4. provider.call(...) — version matrix from Shizuku's IContentProviderCompat.
            val reply = callProvider(provider, authority, method, bundle)
            AppLogger.i(TAG, "getContentProviderExternal call reply=$reply (null=${reply == null})")
            reply
        }

    /**
     * The activity-manager steps both the delivery and [touchProvider] share (steps 1-3 and 5 above), unchanged: the provider is held
     * only while [block] runs, its binder is remembered for [AppStartBinderSender]'s watch, and the hold is always released.
     */
    private inline fun <T> viaExternalProvider(authority: String, block: (provider: Any) -> T): T {
        // 1. IActivityManager via public-but-grey ActivityManager.getService().
        val am = Class.forName("android.app.ActivityManager")
            .getMethod("getService")
            .invoke(null) ?: throw IllegalStateException("ActivityManager.getService() returned null")
        val amClass = am.javaClass

        // 2. getContentProviderExternal(String name, int userId, IBinder token, String tag)
        // Signature stable since API 26; tag param added API 29 (Q) — we target Android 16, so the
        // 4-arg form applies. Resolve by walking declared methods to be resilient to obfuscation.
        val gcpe = amClass.methods.firstOrNull {
            it.name == "getContentProviderExternal" && it.parameterTypes.size == 4
        } ?: throw NoSuchMethodException("getContentProviderExternal(String,int,IBinder,String)")
        val holder = gcpe.invoke(am, authority, USER_0, null, authority)
            ?: throw IllegalStateException("getContentProviderExternal returned null holder for $authority")

        try {
            // 3. holder.provider : IContentProvider (field name "provider" on ContentProviderHolder).
            val provider = holder.javaClass.getField("provider").get(holder)
                ?: throw IllegalStateException("ContentProviderHolder.provider is null")

            runCatching { (provider as? android.os.IInterface)?.asBinder() }.getOrNull()?.let { b ->
                lastProviderBinder = b
                runCatching { onProviderBinder?.invoke(b) }
            }

            return block(provider)
        } finally {
            // 5. removeContentProviderExternal(String name, IBinder token) — best-effort, like Shizuku.
            runCatching {
                amClass.methods.firstOrNull {
                    it.name == "removeContentProviderExternal" && it.parameterTypes.size == 2
                }?.invoke(am, authority, null)
            }.onFailure { AppLogger.w(TAG, "removeContentProviderExternal failed: ${it.message}") }
        }
    }

    /**
     * Reflectively invokes `IContentProvider.call(...)` choosing the overload for the running SDK,
     * mirroring RikkaApps/Shizuku starter/.../IContentProviderCompat.java. On Android 16 (SDK 36) the
     * AttributionSource form is used. Returns the reply Bundle (or null).
     */
    private fun callProvider(provider: Any, authority: String, method: String, bundle: Bundle): Bundle? {
        val providerClass = provider.javaClass
        // SDK 31+ : call(AttributionSource, String authority, String method, String arg, Bundle extras)
        val attributionSource = buildAttributionSource()
        if (attributionSource != null) {
            val m = providerClass.methods.firstOrNull {
                it.name == "call" && it.parameterTypes.size == 5 &&
                    it.parameterTypes[0].name == "android.content.AttributionSource"
            }
            if (m != null) {
                return m.invoke(provider, attributionSource, authority, method, null, bundle) as? Bundle
            }
        }
        // SDK 30 : call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle)
        providerClass.methods.firstOrNull {
            it.name == "call" && it.parameterTypes.size == 6 && it.parameterTypes[0] == String::class.java
        }?.let { return it.invoke(provider, null, null, authority, method, null, bundle) as? Bundle }

        // SDK 29 : call(String callingPkg, String authority, String method, String arg, Bundle)
        providerClass.methods.firstOrNull {
            it.name == "call" && it.parameterTypes.size == 5 && it.parameterTypes[0] == String::class.java
        }?.let { return it.invoke(provider, null, authority, method, null, bundle) as? Bundle }

        throw NoSuchMethodException("No usable IContentProvider.call overload found")
    }

    /**
     * Builds an `AttributionSource` for SDK 31+ via reflection:
     *   new AttributionSource.Builder(Process.myUid()).setPackageName(null).build()
     * Returns null on older SDKs or if the class is unavailable (then the String overloads are tried).
     */
    private fun buildAttributionSource(): Any? = runCatching {
        val builderClass = Class.forName("android.content.AttributionSource\$Builder")
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType)
            .newInstance(Process.myUid())
        // setPackageName(String) -> Builder ; pass null (we are a shell uid with no package).
        builderClass.getMethod("setPackageName", String::class.java).invoke(builder, null)
        builderClass.getMethod("build").invoke(builder)
    }.getOrNull()

    /**
     * FALLBACK delivery — through the system context's ActivityThread, acquired AS the shell package (BabApps #486).
     *
     * The first form of this path called `ContentResolver.call` on the system context. That context's op package is "android", and
     * the activity manager refuses it for this uid: "Given calling package android does not match caller's uid 2000" (measured on
     * A11, A13, A16, A17, G13-A PIN-3). So the provider is acquired through [ShellPackageContext], whose package is the one this
     * uid owns, and called with the same attribution as the primary path. Reflection throughout (hidden APIs). If this path still
     * fails, the primary path's retry is what connects the recorder, as before.
     */
    private fun activityThreadClass(): Class<*> = Class.forName("android.app.ActivityThread")

    private fun deliverViaSystemContext(authority: String, bundle: Bundle, method: String): Bundle? {
        val activityThreadClass = activityThreadClass()
        val at = activityThreadClass.getMethod("systemMain").invoke(null)
            ?: throw IllegalStateException("ActivityThread.systemMain() returned null")
        val system = activityThreadClass.getMethod("getSystemContext").invoke(at) as? android.content.Context
            ?: throw IllegalStateException("getSystemContext() returned null")
        val shell = ShellPackageContext(system)

        val acquire = activityThreadClass.methods.firstOrNull {
            it.name == "acquireProvider" && it.parameterTypes.size == 4 && it.parameterTypes[1] == String::class.java
        } ?: throw NoSuchMethodException("ActivityThread.acquireProvider(Context,String,int,boolean)")
        val provider = acquire.invoke(at, shell, authority, USER_0, true)
            ?: throw IllegalStateException("acquireProvider returned no provider for the authority")
        try {
            val reply = callProvider(provider, authority, method, bundle)
            AppLogger.i(TAG, "system-context call reply=$reply (null=${reply == null})")
            return reply
        } finally {
            runCatching {
                activityThreadClass.methods.firstOrNull { it.name == "releaseProvider" && it.parameterTypes.size == 2 }
                    ?.invoke(at, provider, true)
            }.onFailure { AppLogger.w(TAG, "releaseProvider failed: ${it.message}") }
        }
    }
}

/**
 * A context that says it is the shell package, so the activity manager accepts this recorder's uid when it acquires the app's
 * provider (BabApps #486). Only `getPackageName` and the hidden `getOpPackageName` (which the framework reads by name) answer; every
 * other call goes to the system context.
 */
internal class ShellPackageContext(base: android.content.Context) : android.content.ContextWrapper(base) {
    override fun getPackageName(): String = SHELL_PACKAGE

    /** The package name the activity manager checks against the caller's uid (hidden API on [android.content.Context]). */
    override fun getOpPackageName(): String = SHELL_PACKAGE

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"
    }
}
