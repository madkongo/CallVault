/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import com.baba.callvault.utils.AppLogger
import java.lang.reflect.InvocationTargetException

/**
 * Reads a global setting and system properties IN PROCESS, as the recorder (uid 2000): one binder transaction per read, no process spawn (the `settings` command is a
 * script that execs `cmd`: about two forks per read). The settings provider is held through `IActivityManager.getContentProviderExternal`, which needs no calling-process
 * record (the reason a ContentObserver cannot be registered from here: "Failed to find PID", measured on the OP9, 2026-11-26), then `IContentProvider.call("GET_global", key)`.
 * The same route as scrcpy's ContentProvider helper and [BinderDelivery]. A dead provider (DeadObjectException) is acquired again once.
 */
internal class InProcessSettings(
    private val sdk: Int = android.os.Build.VERSION.SDK_INT,
    /** Gets the provider, held under the given token (the one [release] gives back). */
    private val acquire: (IBinder) -> Any = ::acquireSettingsProvider,
    /** Gives the hold taken under the token back to the activity manager (`removeContentProviderExternal`). */
    private val release: (IBinder) -> Unit = ::releaseSettingsProvider,
) {

    private var provider: Any? = null
    private val token: IBinder = Binder()

    /** Gives the provider hold back (the holder is kept by the activity manager until then). Safe to call twice; the next read acquires again. */
    @Synchronized fun close() {
        if (provider == null) return
        provider = null
        runCatching { release(token) }.onFailure { AppLogger.w(TAG, "the settings provider hold could not be released: ${it.javaClass.simpleName}") }
    }

    /** The value of a global setting; null when the setting is unset. Throws when the read failed (the caller turns that into "no reading"). */
    @Synchronized fun getGlobal(key: String): String? {
        for (attempt in 0..1) {
            val p = provider ?: acquire(token).also { provider = it }
            try {
                return callProvider(p, sdk, SHELL_PACKAGE, "settings", "GET_global", key, null)?.getString("value")
            } catch (e: InvocationTargetException) {
                if (e.targetException is DeadObjectException && attempt == 0) { close(); continue }
                throw e.targetException ?: e
            }
        }
        throw IllegalStateException("settings provider unavailable")
    }

    companion object {
        const val SHELL_PACKAGE = "com.android.shell"
        private const val USER_0 = 0

        /** `SystemProperties.get(key, "")` by reflection: no `getprop` spawn. */
        fun systemProperty(key: String): String =
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String ?: ""

        private const val TAG = "CV:InProcessSettings"
        private const val PROVIDER_NAME = "settings"

        /** The hold [acquireSettingsProvider] took under [token]; without this the activity manager keeps the provider pinned for the life of the process. */
        private fun releaseSettingsProvider(token: IBinder) {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null) ?: throw IllegalStateException("no activity manager")
            val rcpe = am.javaClass.methods.firstOrNull { it.name == "removeContentProviderExternal" && it.parameterTypes.size == 2 }
                ?: throw NoSuchMethodException("removeContentProviderExternal(String,IBinder)")
            rcpe.invoke(am, PROVIDER_NAME, token)
        }

        private fun acquireSettingsProvider(token: IBinder): Any {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null) ?: throw IllegalStateException("no activity manager")
            val gcpe = am.javaClass.methods.firstOrNull { it.name == "getContentProviderExternal" && it.parameterTypes.size == 4 }
                ?: throw NoSuchMethodException("getContentProviderExternal(String,int,IBinder,String)")
            val holder = gcpe.invoke(am, PROVIDER_NAME, USER_0, token, PROVIDER_NAME) ?: throw IllegalStateException("no settings provider holder")
            return holder.javaClass.getField("provider").get(holder) ?: throw IllegalStateException("settings provider is null")
        }

        /**
         * `IContentProvider.call` by SDK (the signature changed twice; scrcpy and Shizuku carry the same matrix):
         *  - Android 10 (29):  call(String callingPkg, String authority, String method, String arg, Bundle extras)
         *  - Android 11 (30):  call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle extras)
         *  - Android 12+ (31+): call(AttributionSource, String authority, String method, String arg, Bundle extras)
         */
        fun callProvider(provider: Any, sdk: Int, pkg: String, authority: String, method: String, arg: String, extras: Bundle?): Bundle? {
            val methods = provider.javaClass.methods.filter { it.name == "call" }
            if (sdk >= 31) {
                val m = methods.firstOrNull { it.parameterTypes.size == 5 && it.parameterTypes[0].name == "android.content.AttributionSource" }
                    ?: throw NoSuchMethodException("IContentProvider.call(AttributionSource, ...) on SDK $sdk")
                return m.invoke(provider, attributionSource(pkg), authority, method, arg, extras) as? Bundle
            }
            if (sdk == 30) {
                val m = methods.firstOrNull { it.parameterTypes.size == 6 && it.parameterTypes[0] == String::class.java }
                    ?: throw NoSuchMethodException("IContentProvider.call(String, String, String, String, String, Bundle) on SDK 30")
                return m.invoke(provider, pkg, null, authority, method, arg, extras) as? Bundle
            }
            val m = methods.firstOrNull { it.parameterTypes.size == 5 && it.parameterTypes[0] == String::class.java }
                ?: throw NoSuchMethodException("IContentProvider.call(String, String, String, String, Bundle) on SDK $sdk")
            return m.invoke(provider, pkg, authority, method, arg, extras) as? Bundle
        }

        private fun attributionSource(pkg: String): Any {
            val builder = Class.forName("android.content.AttributionSource\$Builder").getConstructor(Int::class.javaPrimitiveType).newInstance(android.os.Process.myUid())
            builder.javaClass.getMethod("setPackageName", String::class.java).invoke(builder, pkg)
            return builder.javaClass.getMethod("build").invoke(builder) ?: throw IllegalStateException("AttributionSource.build() returned null")
        }
    }
}
