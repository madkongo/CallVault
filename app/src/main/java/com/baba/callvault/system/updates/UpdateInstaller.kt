/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.baba.callvault.integrations.adb.AdbShell
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.io.File

/**
 * The two install paths of the in-app updater. Callers MUST run [ApkVerifier.isValidUpdate] on the
 * APK first — especially before [installSilentlyViaShell], which will happily install anything.
 *
 * - [installSilentlyViaShell]: zero-tap. STREAMS the verified APK bytes straight into `pm install-write`
 *   over the embedded ADB shell ([ShellInstallSteps]: create, write, call check, commit) — the exact bytes that were
 *   verified are the bytes installed, with no world-readable intermediate file (closing the stage-then-install TOCTOU). Chains a
 *   WRITE_SECURE_SETTINGS re-grant that the surviving shell process runs after the app is replaced,
 *   healing the known grant-drop-on-update wart. Reads pm's own result so a rejected install is
 *   reported promptly instead of masquerading as success.
 * - [installViaPackageInstaller]: standard session install (fallback when the shell can't come up).
 *   Shows the system confirm dialog when required.
 */
object UpdateInstaller {

    private const val TAG = "CV:UpdateInstaller"

    /** Broadcast action [UpdateInstallReceiver] listens on for PackageInstaller session status. */
    const val ACTION_INSTALL_STATUS = "com.baba.callvault.UPDATE_INSTALL_STATUS"

    /** The most one `exec:` read waits for pm's "Success"/"Failure" line. */
    private const val EXEC_POLL_CHUNK = 256

    /** Outcome of a shell install attempt. */
    enum class ShellResult {
        /** Install command accepted the bytes; final confirmation arrives via MY_PACKAGE_REPLACED. */
        DISPATCHED,
        /** pm rejected the install (bad signature, downgrade, storage, …) — reported promptly. */
        FAILED,
        /** The embedded ADB shell could not be brought up (e.g. Developer options off). */
        UNAVAILABLE,
        /** A call is in progress; installing would kill the app and split the recording. Try later. */
        DEFERRED_CALL_IN_PROGRESS
    }

    /** Outcome of a session install attempt (W3-G17 2.3). */
    enum class SessionResult {
        /** The session was committed; the outcome arrives through [UpdateInstallReceiver] and MY_PACKAGE_REPLACED. */
        COMMITTED,
        /** A call was up before the commit; the session was abandoned. */
        CALLED_OFF_CALL,
        /** The session could not be created, written or committed; it was abandoned when one existed. */
        FAILED
    }

    /**
     * Streams [apkFile] into a `pm` install session over the embedded ADB shell: create, write, ask the call gate, commit
     * ([ShellInstallSteps]). Blocking (ADB I/O) — call from a worker thread. The verified file is installed directly with no
     * intermediate copy. The trailing `pm grant …` is run by the (shell-uid, separate) shell process, which survives this app
     * being replaced.
     */
    fun installSilentlyViaShell(context: Context, apkFile: File): ShellResult {
        // Review C3: asked FIRST, before the Shizuku answer below. That answer (UNAVAILABLE) sends the caller to
        // the PackageInstaller, which installs with no prompt on Android 12+, so a Shizuku user's update could
        // replace the app in the middle of a call.
        preInstallVerdict(
            callFree = UpdateCallGate.callFree(context),
            shizukuMode = AppPreferences(context).getPrivilegedMode().needsShizuku,
        )?.let { return it }
        // In Shizuku mode there is no embedded ADB shell to stream through, so do not spend a
        // connection attempt (and a confusing failure in the log) discovering that.
        //
        // UNAVAILABLE, emphatically not FAILED: FAILED means "pm rejected this APK" and raises an
        // update-failed notification, which would be a lie — nothing was rejected and nothing is
        // wrong. UNAVAILABLE is the existing "the shell could not be brought up" answer, and the
        // caller already answers it with the ordinary system installer: one tap instead of zero.
        val size = apkFile.length()
        if (size <= 0L) return ShellResult.FAILED
        // Hold the shared ADB lock for the whole connect+stream so a concurrent daemon launch can't
        // reconnect the transport out from under the in-flight install stream (the "Stream closed
        // mid-send" collision). A daemon launch requested meanwhile simply waits for this to finish.
        return AdbShell.heavyAdbLock.withLockBlocking("the update install") {
            // Asked again once the lock is ours: a call's daemon bring-up holds this lock, so the check above can be
            // seconds old by now, with the call that took the lock already being recorded (review C3).
            if (!UpdateCallGate.callFree(context)) return@withLockBlocking ShellResult.DEFERRED_CALL_IN_PROGRESS
            installLocked(context, apkFile, size)
        }
    }

    /**
     * What happens before any install work, in order: a call in progress defers (whatever the mode), then Shizuku
     * mode has no shell to stream through. Null means go on with the shell install.
     */
    internal fun preInstallVerdict(callFree: Boolean, shizukuMode: Boolean): ShellResult? = when {
        !callFree -> ShellResult.DEFERRED_CALL_IN_PROGRESS
        shizukuMode -> {
            AppLogger.i(TAG, "Shizuku mode: no ADB shell for a silent install; using the system installer")
            ShellResult.UNAVAILABLE
        }
        else -> null
    }

    private fun installLocked(context: Context, apkFile: File, size: Long): ShellResult {
        if (!AdbShell.asAdbUser(context, "the updater") { AdbShell.ensureConnected(context) }) {
            AppLogger.w(TAG, "Silent install unavailable: embedded ADB shell did not connect")
            return ShellResult.UNAVAILABLE
        }
        // Connecting can take many seconds; a call may have started meanwhile. Look again before the first byte goes (the
        // steps look once more AFTER the bytes).
        if (!UpdateCallGate.callFree(context)) return ShellResult.DEFERRED_CALL_IN_PROGRESS
        val result = ShellInstallSteps.install(
            exec = AdbExec(context),
            apk = apkFile,
            size = size,
            pkg = context.packageName,
            callFree = { UpdateCallGate.callFree(context) },
            log = { CallEndLog.record(context, it) },
        )
        if (result == ShellResult.DISPATCHED) AppLogger.i(TAG, "Silent update install dispatched (streamed pm install)")
        return result
    }

    /**
     * The embedded-ADB [ShellInstallSteps.Exec]: `exec:` (raw, no PTY) is REQUIRED for streaming the binary APK to stdin; `shell:`
     * would corrupt or prematurely close the stream (the "Stream closed mid-send" failure this fixes).
     */
    private class AdbExec(private val context: Context) : ShellInstallSteps.Exec {
        override fun run(command: String, stdin: File?, readBudgetMs: Long): ShellInstallSteps.Reply {
            val text = StringBuilder()
            try {
                AdbShell.openExec(context, command).use { shell ->
                    if (stdin != null) {
                        shell.openOutputStream().use { output ->
                            stdin.inputStream().use { it.copyTo(output) }
                            output.flush()
                        }
                    }
                    // A read exception / EOF now means the app is being replaced (or the command ended): what was read is the answer.
                    runCatching {
                        shell.openInputStream().use { input ->
                            val deadline = System.currentTimeMillis() + readBudgetMs
                            val buffer = ByteArray(EXEC_POLL_CHUNK)
                            while (System.currentTimeMillis() < deadline) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read > 0) text.append(String(buffer, 0, read))
                                if (text.contains("Success") || text.contains("Failure")) break
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                return ShellInstallSteps.Reply.Dropped
            }
            return ShellInstallSteps.Reply.Text(text.toString())
        }
    }

    /**
     * Standard PackageInstaller session commit of the VERIFIED [apkFile] (streamed straight into the
     * session — same bytes that were verified). Status is delivered to [UpdateInstallReceiver] via
     * [ACTION_INSTALL_STATUS]; USER_ACTION_NOT_REQUIRED is requested so the install is silent when
     * Android allows it, otherwise the system prompts.
     *
     * Any exit but [SessionResult.COMMITTED] abandons the session if one was created (W3-G17 2.3), and every older session of
     * ours is abandoned first: one pending confirm at a time (W3-G17 2.6).
     */
    fun installViaPackageInstaller(
        context: Context,
        apkFile: File,
        installer: PackageInstaller = context.packageManager.packageInstaller,
        log: (SafeLine) -> Unit = { CallEndLog.record(context, it) },
    ): SessionResult {
        var sessionId = NO_SESSION
        return try {
            abandonOwnSessions(context, context.packageName, installer, log)
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                if (Build.VERSION.SDK_INT >= 31) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            sessionId = installer.createSession(params)
            val result = commitSession(context, installer, sessionId, apkFile)
            if (result != SessionResult.COMMITTED) sessionId = NO_SESSION
            result
        } catch (e: Exception) {
            log(SafeLine.of(SystemLines.UPDATE_SESSION_THROWN, Arg.cls(e)))
            if (sessionId != NO_SESSION) abandon(context, installer, sessionId, AbandonPlace.SESSION_API, log)
            SessionResult.FAILED
        }
    }

    private fun commitSession(context: Context, installer: PackageInstaller, sessionId: Int, apkFile: File): SessionResult =
        installer.openSession(sessionId).use { session ->
            session.openWrite("callvault-update", 0, apkFile.length()).use { out ->
                apkFile.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            // Review C3: the last moment the install can still be called off. This path installs with no prompt on
            // Android 12+, so it is gated exactly like the shell install; the abandoned session leaves the
            // "update available" notification for after the call.
            if (!UpdateCallGate.callFree(context)) {
                session.abandon()
                return@use SessionResult.CALLED_OFF_CALL
            }
            val statusIntent = Intent(ACTION_INSTALL_STATUS).setPackage(context.packageName)
            val statusReceiver = PendingIntent.getBroadcast(
                context, sessionId, statusIntent,
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            session.commit(statusReceiver.intentSender)
            SessionResult.COMMITTED
        }

    /** Abandons every open session of [pkg] (W3-G17 2.6). Returns how many were abandoned. Never throws. */
    internal fun abandonOwnSessions(context: Context, pkg: String, installer: PackageInstaller, log: (SafeLine) -> Unit): Int {
        val mine = runCatching { installer.mySessions.filter { it.appPackageName == pkg } }.getOrDefault(emptyList())
        var abandoned = 0
        mine.forEach { info -> if (abandon(context, installer, info.sessionId, AbandonPlace.OLDER_SESSION, log)) abandoned++ }
        if (abandoned > 0) log(SafeLine.of(SystemLines.UPDATE_SESSIONS_ABANDONED, Arg.count(abandoned)))
        return abandoned
    }

    /**
     * One abandon in `runCatching`; a failure is logged, never thrown. The id is recorded BEFORE the abandon: Android answers an
     * abandoned committed session with a failure status, and [UpdateInstallReceiver] must read it as ours, not as a failed install
     * (it would wipe a newer attempt's pending tag). An abandon that threw takes the id back out.
     */
    internal fun abandon(context: Context, installer: PackageInstaller, sessionId: Int, place: AbandonPlace, log: (SafeLine) -> Unit): Boolean {
        AbandonedSessions.note(context, sessionId)
        return runCatching { installer.abandonSession(sessionId) }
            .onFailure {
                AbandonedSessions.consume(context, sessionId)
                log(SafeLine.of(SystemLines.UPDATE_ABANDON_FAILED, Arg.code(place)))
            }
            .isSuccess
    }

    private const val NO_SESSION = -1
}
