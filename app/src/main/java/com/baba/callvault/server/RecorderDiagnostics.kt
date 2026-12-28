/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.SafeWire
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.lang.ref.WeakReference

/**
 * The ONE place the app reads the recorder's `captureDiagnostics()` answer (BabApps #484 W, design W3-G12B2 §5.2 rule 3;
 * DiagnosticsChokeGuardTest bans the call elsewhere). Machine lines (finish line, levels, track, recovery marker) are never
 * wire-encoded, so [Read.plain] holds the same bytes as the raw answer for them and every parser reads it unchanged. A free-text
 * field the recorder sent through [SafeWire] is decoded into [Read.lines] and replaced by its render in `plain`, only when the
 * host runs OUR installed APK; otherwise it is a skeleton. An older recorder's plain text works as before.
 *
 * Costs: no extra binder call for an answer with no field. With a field, `hostApkPath()` is asked once per binder (and install
 * path) and the answer cached; a failed ask is not cached, so the next read asks again. An exception from
 * `captureDiagnostics()` itself is the caller's, as before (a DeadObjectException still means "lost").
 */
object RecorderDiagnostics {

    /** [plain]: the answer with each field replaced by its render. [lines]: the decoded fields, in order. */
    class Read internal constructor(val plain: String, val lines: List<SafeLine>)

    /** @return null when the recorder gave no answer (an older one), as `captureDiagnostics()` does. */
    fun read(service: IRecorderService, installedApkPath: String?): Read? {
        val raw = service.captureDiagnostics() ?: return null
        if (!SafeWire.hasField(raw)) return Read(raw, emptyList())
        return plainOf(raw, hostIsOurs(service, installedApkPath))
    }

    /** The typed lines in [raw], a text the recorder answered to another ask (its crash record), under the same trust rule as [read]. */
    internal fun typed(service: IRecorderService, raw: String, installedApkPath: String?): List<SafeLine> =
        if (SafeWire.hasField(raw)) plainOf(raw, hostIsOurs(service, installedApkPath)).lines else emptyList()

    internal fun plainOf(raw: String, trusted: Boolean): Read =
        SafeWire.rewrite(raw, trusted).let { Read(it.plain, it.lines) }

    private class Trust(val binder: WeakReference<IBinder>, val apk: String, val trusted: Boolean)

    @Volatile private var trust: Trust? = null

    private fun hostIsOurs(service: IRecorderService, installedApkPath: String?): Boolean {
        if (installedApkPath.isNullOrEmpty()) return false
        val binder = runCatching { service.asBinder() }.getOrNull() ?: return false
        trust?.takeIf { it.binder.get() === binder && it.apk == installedApkPath }?.let { return it.trusted }
        val answer = try {
            service.hostApkPath()
        } catch (t: Throwable) {
            SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(RecorderLines.RECORDER_TEXT_UNTRUSTED))
            return false
        }
        val ok = answer != null && answer == installedApkPath
        trust = Trust(WeakReference(binder), installedApkPath, ok)
        if (!ok) SetupLog.w(SetupTag.RECORDER_CONN, SafeLine.of(RecorderLines.RECORDER_TEXT_UNTRUSTED))
        return ok
    }

    internal fun forgetTrustForTest() {
        trust = null
    }
}
