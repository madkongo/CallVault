/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.Looper
import android.os.Process
import androidx.annotation.Keep
import com.baba.callvault.utils.AppLogger

/**
 * CallVault Plan 5, Tasks 1–2 — PRODUCTION persistent privileged recorder daemon.
 *
 * A bare `app_process` entrypoint (shell uid 2000, NO Android Activity) launched DETACHED so it
 * survives Wireless debugging being turned OFF (proven by the spike's setsid-detach technique). It
 * exposes an [IRecorderService] over binder and PUSHES that binder to the app's exported
 * [RecorderBinderProvider] (authority [RecorderBinderProvider.AUTHORITY]) the same way the Shizuku
 * server pushes its binder to a client app. The app then drives recording over that binder with NO
 * ADB — even while WD is OFF.
 *
 * **This class is only the way in.** What the daemon can actually do lives in [RecorderServiceImpl],
 * which is deliberately host-agnostic so a Shizuku user service can offer exactly the same recorder
 * without a second copy of it (`docs/dev-notes/2026-08-24-shizuku-support-plan.md`).
 *
 * FQCN app_process invokes (its `static void main(String[])`):
 *   `com.baba.callvault.server.RecorderServer`
 *
 * Ported from the proven spike:
 *  • persistserver/BinderDebugDaemon — looper prep, [IRecorderService.Stub] pattern, binder delivery
 *    (extracted to [BinderDelivery]).
 *  • persistserver/AudioCaptureDaemon — scrcpy child + CLIENT LocalSocket + ScrcpyClient → muxer
 *    (extracted to [RecorderSession]).
 *  • Shizuku — RikkaApps/Shizuku — server/.../ShizukuService for the overall command-channel shape.
 *
 * Args (positional): `[apkPath, (optional) authority]`. `apkPath` is the daemon's own APK
 * (`applicationInfo.sourceDir`), used to self-extract scrcpy ([ScrcpyJarExtractor]).
 */
@Keep
object RecorderServer {

    private const val TAG = "CV:RecorderServer"

    /** The exit status of a recorder that was started without its secret (W3-G13 §16.1). */
    private const val MISSING_SECRET_EXIT = 3

    /**
     * app_process entrypoint. Prepares a looper (binder transactions dispatch on it and the
     * system-context delivery fallback's ContentResolver expects a Looper thread — mirrors Shizuku's
     * server thread), builds + delivers the stub, then loops until SIGTERM.
     *
     * @param args `[apkPath, (optional) authority]`.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        // SafeLog (BabApps #484): this process installs no LogSalt and no Vocabulary, by design. It has no app files and no per-install
        // salt, so a key prints `k:?` and a skeleton prints placeholders; everything it says travels to the app, which logs it there.
        // SafeLogStartTest holds this, and that no file under server/ starts the safe-log pieces.
        // W3-G06 §7 / W3-G13: `--selfcheck` is handled FIRST, before any state, looper or delivery. It proves this build's classes load and
        // the runtime answers; it never reads the launch secret and never delivers.
        if (args.firstOrNull() == RecorderProcessFilter.SELF_CHECK_ARG) {
            // The marker text is G06's (`cv\u002dselfcheck`); written with an escape so it is not read as a thread name by the closed-list scan.
            println("cv\u002dselfcheck ok api=${android.os.Build.VERSION.SDK_INT}")
            return
        }
        // This bare process never gets Process.setStartTimes, so its own start is stamped here (BabApps #533 R2-2).
        RecorderUptime.mark(android.os.SystemClock.elapsedRealtime())
        val pid = Process.myPid()
        val uid = Process.myUid()
        // W3-G06 §5.3 (#277): first of all, so a recorder that dies while it starts leaves a line the next one can report.
        RecorderStartupLog.install(uid, pid)
        // G04-D2 §2.10: the parent at start, read first thing: for a hand-over successor it is the stale daemon (the stay rule reads it).
        val parentAtStart = runCatching { android.system.Os.getppid() }.getOrDefault(-1)

        // W3-G13 §3.1, §16.3: the launch secret and certificate hash arrive in the environment (never on a command line). Read once,
        // removed from the native environment, kept in memory. A recorder with neither a secret nor the fallback marker would deliver
        // without proof, which the app refuses: it exits here and the launcher retries (a failed read, never "an older build").
        val trust = DaemonTrust.read { name -> android.system.Os.getenv(name) }
        DaemonTrust.scrub { name -> runCatching { android.system.Os.unsetenv(name) } }
        DaemonTrust.install(trust)
        if (trust.mustExit) {
            println("install secret missing")
            AppLogger.e(TAG, "install secret missing; exiting without delivering")
            // Not an exception, so neither the catch nor the uncaught handler would leave a trace: the next recorder tells this one.
            RecorderStartupLog.recordStage(RecorderStartupLog.Stage.SECRET, uid, pid)
            kotlin.system.exitProcess(MISSING_SECRET_EXIT)
        }

        // Pre-detach logs: visible in the launching adb shell BEFORE the pipe closes; after detach
        // stdio is /dev/null. AppLogger.* still reaches logcat while WD is ON.
        println("RecorderServer starting pid=$pid uid=$uid args=${args.size}")
        AppLogger.i(TAG, "RecorderServer starting pid=$pid uid=$uid args=${args.size}")

        if (args.isEmpty()) {
            AppLogger.e(TAG, "Expected at least 1 arg: <apkPath> [authority]")
            RecorderStartupLog.recordStage(RecorderStartupLog.Stage.ARGS, uid, pid)
            return
        }
        val parsed = RecorderArgs.parse(args)!!
        val apkPath = parsed.apkPath
        val authority = parsed.authority
        // Set when a running recorder started this process to replace it (clears a stuck microphone op, GitHub #92).
        val successorNonce = parsed.nonce

        // Which start-up step is running, so a failure is told as the step that threw (delivery apart from the rest).
        var stage = RecorderStartupLog.Stage.MAIN
        try {
            // A main looper is required (binder dispatch + system-context ContentResolver fallback).
            Looper.prepareMainLooper()

            // NOTE: scrcpy is NOT extracted here anymore — the direct AudioRecord path needs no jar, and
            // the scrcpy fallback re-extracts on demand ([RecorderServiceImpl.startWithFallback]). Keeps
            // daemon boot fast so a relaunch after an Athena reap is ready sooner (the cold-start that a
            // call races).

            DeliveryGuard.install(apkPath)
            val stub = RecorderServiceImpl(apkPath)
            DeliveryGuard.onAppId = stub.clientPolicy::learn
            runCatching { HeldCause.clearLeftovers() }
                .onSuccess { AppLogger.i(TAG, "held-cause files: removed ${it.deleted} of gone recorders, kept ${it.kept} (owner running or unknown)") }
            DeliveryGuard.onHeld = { word -> HeldCause.note(word) }
            stub.deliveryAuthority = authority
            if (successorNonce != null) AppLogger.i(TAG, "started as a successor (nonce ${successorNonce.take(8)}…)")
            stage = RecorderStartupLog.Stage.DELIVERY
            val delivered = if (successorNonce != null) {
                val result = BinderDelivery.deliverSuccessorResult(stub.asBinder(), authority, successorNonce, apkPath)
                val accepted = result == DeliveryResult.ACCEPTED
                if (SuccessorExit.mustExit(successorNonce, accepted)) {
                    // G04-D2 §2.10: a hand-over successor whose app died after the old recorder was killed is the one host left; it stays.
                    val why = SuccessorStay.decide(
                        result, parsed.handover, parsed.stalePid, parentAtStart,
                        parentChangedWithin = { awaitReparented(parentAtStart) },
                        otherHosts = { StaleRecorderScan(pid, kill = {}, log = {}, warn = {}).otherHostCountOrNull() },
                    )
                    if (why != SuccessorStay.Why.STAY) {
                        // Nobody is waiting for this successor (timed out, app restarted, or a call began): never run beside the old one.
                        AppLogger.w(TAG, "the app did not take this successor recorder; exiting (${why.name})")
                        kotlin.system.exitProcess(0)
                    }
                    HandoverStay.stayed = true
                    AppLogger.w(TAG, "the app did not take this hand-over successor and the stale recorder is gone; staying as the one recorder")
                }
                accepted
            } else {
                BinderDelivery.deliverBinderToApp(stub.asBinder(), authority)
            }
            stage = RecorderStartupLog.Stage.MAIN
            AppLogger.i(TAG, "Binder delivery finished ok=$delivered; entering Looper.loop()")
            // So an app process that starts later (after the app was stopped) can reuse this daemon (BabApps item 115).
            AppStartBinderSender.register(stub.asBinder(), authority, apkPath, { stub.isRecording() }, { stub.stopRecording() })

            // Keep the process + binder alive so the app can call us back over IPC, possibly while WD
            // is OFF. Ends on SIGTERM or destroy().
            // Enlarge the main log buffer once (BabApps #95), off the delivery path and only if the shell may.
            Thread {
                // Once per boot (review R7): a recorder that restarts often used to fork `logcat -G` on every start.
                val marker = LogcatGrowMarker.forShell()
                if (!marker.shouldGrow()) {
                    AppLogger.i(TAG, "logcat main buffer already enlarged in this boot; not asking again")
                    return@Thread
                }
                val out = runCatching { DiagnosticDumps.run("logcat_grow_host", null) }.getOrNull()
                if (out != null) marker.markGrown()
                AppLogger.i(TAG, "logcat main buffer enlarged to 16M: " + (if (out == null) "refused or failed" else out.trim().ifEmpty { "ok" }))
            }.apply { isDaemon = true; name = "cv-logcat-grow" }.start()
            // Started: from here the start-up ring stays silent (a later crash is the recorder's death, seen by the app, not a start-up failure).
            RecorderStartupLog.markStarted()
            Looper.loop()
        } catch (t: Throwable) {
            RecorderStartupLog.recordFailure(stage, t, uid, pid)
            AppLogger.e(TAG, "RecorderServer fatal: ${t.message}", t)
        }
    }

    /** Polls up to 1 s for `getppid()` to stop being [parentAtStart]: the stale daemon is gone and this process was re-parented. */
    private fun awaitReparented(parentAtStart: Int): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + REPARENT_WAIT_MS
        while (true) {
            val now = runCatching { android.system.Os.getppid() }.getOrNull() ?: return false
            if (now != parentAtStart) return true
            if (android.os.SystemClock.elapsedRealtime() >= deadline) return false
            runCatching { Thread.sleep(REPARENT_POLL_MS) }
        }
    }

    private const val REPARENT_WAIT_MS = 1_000L
    private const val REPARENT_POLL_MS = 100L
}

/** Set once by a hand-over successor that stayed as the one host; read by `diagnosticDump(handover_stayed)` (the app logs `HO_STAYED`). */
internal object HandoverStay {
    const val DUMP_KEY = "handover_stayed"
    @Volatile var stayed: Boolean = false
}
