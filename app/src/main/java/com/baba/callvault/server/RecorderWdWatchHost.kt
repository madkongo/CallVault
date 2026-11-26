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
import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * The real phone behind [RecorderWdWatch], and the one watch per recorder process. Measured on the OP9 (2026-11-26): uid 2000 CAN write the external copy and the
 * app CAN read it; a SIGTERM leaves no final record, so a recorder death is a coverage break the app asks about.
 */
internal object RecorderWdWatchHost {
    private const val TAG = "CV:WdWatch"
    private const val KEY = "adb_wifi_enabled"
    private const val OWN_WRITE_MS = 10_000L
    private const val APP_CONNECTED_MS = 120_000L
    private const val PROCESS_CAP_MS = 1_500L

    private val external = File("/sdcard/Android/data/${BuildConfig.APPLICATION_ID}/files")
    private val own = File("/data/local/tmp/callvault")

    @Volatile private var watch: RecorderWdWatch? = null
    @Volatile private var ownWriteValue = -1
    @Volatile private var ownWriteAt = 0L

    /** The recorder wrote [value] to the switch (called by the write path), so the change it causes is flagged ours. */
    fun noteOwnWrite(value: Int) { ownWriteValue = value; ownWriteAt = SystemClock.elapsedRealtime() }

    @Synchronized fun start(handler: Handler) {
        if (watch != null) return
        val w = RecorderWdWatch(Phone(handler), WdWatchLog(listOf(own, external))) { AppLogger.i(TAG, it) }
        watch = w
        handler.post { runCatching { w.start() }.onFailure { AppLogger.w(TAG, "the Wireless debugging watch could not start: ${it.javaClass.simpleName}") } }
    }

    /** The answer for the app; null while no watch runs. */
    fun since(bootId: Int, seq: Long): Array<String>? = watch?.since(bootId, seq)

    private class Phone(private val handler: Handler) : WdWatchPhone {
        private val boot: Int by lazy { WirelessDebuggingApproval.getGlobalSetting("boot_count")?.toIntOrNull() ?: -1 }
        private var observerKept: ContentObserver? = null

        override fun readValue(): Int = WirelessDebuggingApproval.getGlobalSetting(KEY)?.toIntOrNull() ?: -1
        override fun bootCount(): Int = boot
        override fun wallMs(): Long = System.currentTimeMillis()
        override fun elapsedMs(): Long = SystemClock.elapsedRealtime()

        override fun lookAround(atEpochMs: Long): Pair<String, String> {
            val fields = WdEvidenceProbe.collect(atEpochMs, BuildConfig.APPLICATION_ID).split(';').drop(1)
                .mapNotNull { f -> f.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            val focus = fields["focus"]?.let { if (it.startsWith("pkg:")) WdWatchRecord.focusPackage(it.removePrefix("pkg:")) else it } ?: "na"
            return focus to (fields["adbmgr"] ?: "na")
        }

        override fun appProcessAlive(): Boolean =
            BoundedProcess.run(arrayOf("/system/bin/pidof", BuildConfig.APPLICATION_ID), PROCESS_CAP_MS) { it.readBytes() }.let { !it.timedOut && it.exitCode == 0 }

        override fun appConnected(): Boolean = (AppStartBinderSender.sinceLastClientCallMs() ?: Long.MAX_VALUE) < APP_CONNECTED_MS

        override fun shutdownRequested(): Boolean =
            BoundedProcess.run(arrayOf("/system/bin/getprop", "sys.shutdown.requested"), PROCESS_CAP_MS) { String(it.readBytes()).trim() }.let { !it.timedOut && !it.value.isNullOrEmpty() }

        override fun ownWriteRecent(value: Int): Boolean = ownWriteValue == value && SystemClock.elapsedRealtime() - ownWriteAt in 0..OWN_WRITE_MS

        override fun postDelayed(delayMs: Long, job: () -> Unit) { handler.postDelayed({ runCatching(job) }, delayMs) }

        /** Through IContentService, as a process with no Context has no ContentResolver. Any failure is unwrapped to its real cause. */
        override fun registerObserver(onChange: () -> Unit): String? = try {
            val obs = object : ContentObserver(handler) { override fun onChange(selfChange: Boolean, uri: Uri?) = onChange() }
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "content") as? IBinder
                ?: throw IllegalStateException("no content service")
            val service = Class.forName("android.content.IContentService\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
            val transport = ContentObserver::class.java.getMethod("getContentObserver").invoke(obs)
            val method = service.javaClass.methods.filter { it.name == "registerContentObserver" }.maxByOrNull { it.parameterTypes.size }
                ?: throw NoSuchMethodException("registerContentObserver")
            var ints = 0
            val args = method.parameterTypes.map { type ->
                when {
                    type == Uri::class.java -> Settings.Global.getUriFor(KEY)
                    type == java.lang.Boolean.TYPE -> false
                    type.name == "android.database.IContentObserver" -> transport
                    type == Integer.TYPE -> if (ints++ == 0) 0 else android.os.Build.VERSION.SDK_INT // the user, then the target SDK
                    else -> null
                }
            }
            method.invoke(service, *args.toTypedArray())
            observerKept = obs // IContentObserver's transport holds the observer weakly
            null
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            "${cause.javaClass.simpleName}: ${cause.message?.take(80)}"
        }
    }
}
