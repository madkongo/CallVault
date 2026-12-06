/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines

/** What the recorder answered to [com.baba.callvault.server.IRecorderService.reassertA11yUid] (BabApps #522); a closed set, never the raw text. */
internal enum class A11yObserverReply {
    QUEUED, NO_CALL, OLD_RECORDER, NO_RECORDER, FAILED;

    companion object {
        /** A recorder without the transaction answers null (empty reply): the old recorder keeps no list, so there is nothing to put back. */
        fun of(answer: String?): A11yObserverReply = when (answer) {
            null -> OLD_RECORDER
            "v1;queued" -> QUEUED
            "v1;no-call" -> NO_CALL
            else -> FAILED
        }
    }
}

/**
 * Watches the two settings Android rewrites the accessibility-uid list for (ENABLED_ACCESSIBILITY_SERVICES, ACCESSIBILITY_ENABLED) and calls [onChange] on
 * [looper]. The recorder (shell uid) cannot register a ContentObserver (measured on the OP9), so the app does and tells it (BabApps #522, design §3 trigger a).
 * [onChange] must be quick and must not touch disk or the main looper's work.
 */
internal class A11yListObserver(private val resolver: ContentResolver, looper: Looper, private val onChange: () -> Unit) {
    private val observer = object : ContentObserver(Handler(looper)) {
        override fun onChange(selfChange: Boolean) = this@A11yListObserver.onChange()
    }

    fun register() {
        URIS.forEach { resolver.registerContentObserver(it, false, observer) }
    }

    fun unregister() = resolver.unregisterContentObserver(observer)

    companion object {
        val URIS: List<Uri> = listOf(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
        )
    }
}

/**
 * The observer's lifetime: started when an app call's recording starts, stopped when it ends; nothing is observed between calls. Its own thread (never the
 * main looper) carries the binder call, which the recorder answers at once. At most [MAX_TELLS] a call.
 */
internal object A11yCallWatch {
    private const val TAG = "CV:A11yWatch"
    const val MAX_TELLS = 20

    private var thread: HandlerThread? = null
    private var watch: A11yListObserver? = null
    private var tells = 0

    @Synchronized
    fun start(context: android.content.Context) {
        if (watch != null) return
        val t = HandlerThread("cv-a11y-watch").also { it.start() }
        val app = context.applicationContext
        tells = 0
        watch = A11yListObserver(app.contentResolver, t.looper) { tell(app) }.also { it.register() }
        thread = t
    }

    @Synchronized
    fun stop() {
        runCatching { watch?.unregister() }
        watch = null
        thread?.quitSafely()
        thread = null
    }

    private fun tell(context: android.content.Context) {
        val n = synchronized(this) { ++tells }
        if (n > MAX_TELLS) return
        val reply = runCatching { A11yObserverReply.of(RecorderConnection.service?.reassertA11yUid("app_observer")).takeIf { RecorderConnection.service != null } ?: A11yObserverReply.NO_RECORDER }
            .getOrElse { AppLogger.w(TAG, "reassertA11yUid failed: ${it.javaClass.simpleName}"); A11yObserverReply.FAILED }
        CallEndLog.record(context, SafeLine.of(VoipLines.RT_A11Y_OBSERVER, Arg.code(reply), Arg.count(n)))
    }
}
