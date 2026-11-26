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
import java.lang.reflect.InvocationTargetException

/**
 * Reads a global setting and system properties IN PROCESS, as the recorder (uid 2000): one binder transaction per read, no process spawn (the `settings` command is a
 * script that execs `cmd`: about two forks per read). The settings provider is held through `IActivityManager.getContentProviderExternal`, which needs no calling-process
 * record (the reason a ContentObserver cannot be registered from here: "Failed to find PID", measured on the OP9, 2026-11-26), then `IContentProvider.call("GET_global", key)`.
 * The same route as scrcpy's ContentProvider helper and [BinderDelivery]. A dead provider (DeadObjectException) is acquired again once.
 */
internal class InProcessSettings(private val sdk: Int = android.os.Build.VERSION.SDK_INT, private val acquire: () -> Any = ::acquireSettingsProvider) {

    private var provider: Any? = null
    private val token: IBinder = Binder()

    /** The value of a global setting; null when the setting is unset. Throws when the read failed (the caller turns that into "no reading"). */
    @Synchronized fun getGlobal(key: String): String? {
        for (attempt in 0..1) {
            val p = provider ?: acquire().also { provider = it }
            try {
                return callProvider(p, sdk, SHELL_PACKAGE, "settings", "GET_global", key, null)?.getString("value")
            } catch (e: InvocationTargetException) {
                if (e.targetException is DeadObjectException && attempt == 0) { provider = null; continue }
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

        private fun acquireSettingsProvider(): Any {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null) ?: throw IllegalStateException("no activity manager")
            val gcpe = am.javaClass.methods.firstOrNull { it.name == "getContentProviderExternal" && it.parameterTypes.size == 4 }
                ?: throw NoSuchMethodException("getContentProviderExternal(String,int,IBinder,String)")
            val holder = gcpe.invoke(am, "settings", USER_0, Binder(), "settings") ?: throw IllegalStateException("no settings provider holder")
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
