/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.baba.callvault.BuildConfig
import java.io.File

/**
 * DEBUG BUILDS ONLY: the measurement probe for BabApps #454 / G04-A round 6, step 0. Every action answers "release build: no probe" in a
 * release build. It measures three things the daemon-side Wireless-debugging watch depends on, as the shell user (uid 2000):
 *  - `observer`: does a ContentObserver on `Settings.Global adb_wifi_enabled` get its callbacks? (registered through IContentService,
 *    as a process with no Context has no ContentResolver)
 *  - `external`: can the recorder write a copy of the probe log into the app's external files folder, and (the app reads it) can the app read it?
 *  - `sigterm`: does a SIGTERM/SIGHUP handler get to write a final line, "stopping, WD=<value>"?
 * Every line goes to `/data/local/tmp/callvault-wd-probe.log`, to the external copy and to logcat tag CvWdProbe. No names, numbers or SSIDs.
 * Remove before release: the real watch (wdWatchSince) replaces this.
 */
internal object RecorderWdProbe {

    private const val TAG = "CvWdProbe"
    private const val TMP_LOG = "/data/local/tmp/callvault-wd-probe.log"
    const val COPY_NAME = "callvault-wd-probe.txt"
    private const val KEY = "adb_wifi_enabled"
    private const val MAX_BYTES = 16 * 1024L

    /** Kept strongly: IContentObserver's transport only holds the observer weakly. */
    @Volatile private var observer: ContentObserver? = null
    @Volatile private var signalsInstalled = false

    fun run(action: String?, handler: Handler): String {
        if (!BuildConfig.DEBUG) return "release build: no probe"
        return try {
            when (action) {
                "observer" -> registerObserver(handler)
                "external" -> { note("external copy requested"); "external copy written: ${copyExternal()}" }
                "sigterm" -> installSignalHandlers()
                "all" -> listOf(registerObserver(handler), installSignalHandlers(), run("external", handler)).joinToString(" | ")
                "status" -> "uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()} observer=${observer != null} signals=$signalsInstalled wd=${readWd()}"
                else -> "unknown action $action"
            }
        } catch (t: Throwable) {
            note("probe $action failed: ${t.javaClass.simpleName} ${t.message?.take(120)}")
            "failed: ${t.javaClass.simpleName} ${t.message?.take(120)}"
        }
    }

    private fun readWd(): String = runCatching { WirelessDebuggingApproval.getGlobalSetting(KEY) }.getOrNull() ?: "unreadable"

    private fun registerObserver(handler: Handler): String {
        if (observer != null) return "observer already registered"
        val obs = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                note("observer callback: self=$selfChange wd=${readWd()} wd_uri_set=${uri != null}")
                runCatching { copyExternal() }
            }
        }
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "content") as? IBinder
            ?: return "no content service"
        val service = Class.forName("android.content.IContentService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
        val transport = ContentObserver::class.java.getMethod("getContentObserver").invoke(obs)
        val method = service.javaClass.methods.filter { it.name == "registerContentObserver" }.maxByOrNull { it.parameterTypes.size }
            ?: return "no registerContentObserver"
        var ints = 0
        val args = method.parameterTypes.map { type ->
            when {
                type == Uri::class.java -> Settings.Global.getUriFor(KEY)
                type == java.lang.Boolean.TYPE -> false
                type.name == "android.database.IContentObserver" -> transport
                type == Integer.TYPE -> if (ints++ == 0) 0 else android.os.Build.VERSION.SDK_INT // user handle, then target SDK
                else -> null
            }
        }
        method.invoke(service, *args.toTypedArray())
        observer = obs
        note("observer registered (${method.parameterTypes.size} params), wd=${readWd()}")
        return "observer registered, wd=${readWd()}"
    }

    private fun installSignalHandlers(): String {
        if (signalsInstalled) return "signal handlers already installed"
        val parts = ArrayList<String>()
        try {
            val signalCls = Class.forName("sun.misc.Signal")
            val handlerCls = Class.forName("sun.misc.SignalHandler")
            val proxy = java.lang.reflect.Proxy.newProxyInstance(handlerCls.classLoader, arrayOf(handlerCls)) { _, m, a ->
                if (m.name == "handle") { note("signal ${a?.firstOrNull()} received, stopping, WD=${readWd()}"); System.exit(143) }
                null
            }
            for (name in listOf("TERM", "HUP")) {
                runCatching { signalCls.getMethod("handle", signalCls, handlerCls).invoke(null, signalCls.getConstructor(String::class.java).newInstance(name), proxy) }
                    .onSuccess { parts.add("SIG$name handler installed") }
                    .onFailure { parts.add("SIG$name not installed: ${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}") }
            }
        } catch (t: Throwable) {
            parts.add("sun.misc.Signal unavailable: ${t.javaClass.simpleName}")
        }
        Runtime.getRuntime().addShutdownHook(Thread { note("shutdown hook ran, stopping, WD=${readWd()}") })
        parts.add("shutdown hook added")
        signalsInstalled = true
        note(parts.joinToString("; "))
        return parts.joinToString("; ")
    }

    /** Copies the probe log to the app's external files folder (world-readable) and says how it went. */
    private fun copyExternal(): String {
        val dir = File("/sdcard/Android/data/${BuildConfig.APPLICATION_ID}/files")
        dir.mkdirs()
        val target = File(dir, COPY_NAME)
        val text = runCatching { File(TMP_LOG).readText() }.getOrDefault("(no probe log yet)\n")
        target.writeText(text.takeLast(MAX_BYTES.toInt()))
        target.setReadable(true, false)
        target.setWritable(true, false)
        return "${target.path} ${target.length()} bytes"
    }

    private fun note(line: String) {
        val full = "wall=${System.currentTimeMillis()} elapsed=${SystemClock.elapsedRealtime()} uid=${android.os.Process.myUid()} $line"
        Log.i(TAG, full)
        runCatching {
            val f = File(TMP_LOG)
            if (f.length() > MAX_BYTES) f.delete()
            f.appendText(full + "\n")
            f.setReadable(true, false)
        }
    }
}
