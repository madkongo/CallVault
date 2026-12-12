/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.baba.callvault.data.health.SetupHealthStore
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderApiLevel
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.TakeoverTrace
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.CallAudioRoute
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
import java.security.MessageDigest

/**
 * The engine's half of a takeover (G02-D2, BabApps #400): every platform or binder read the receiver needs, each one bounded or local, and
 * the one place the phone's last known capture shape is read and written. The receiver stays Context-less; this holds the Context.
 */
object EngineTakeoverHooks {

    fun build(
        context: Context, service: IRecorderService, source: String, resilientAvailable: () -> Boolean, part1Route: () -> RouteClass? = { null },
        onGate: (GateVerdict, Boolean) -> Unit = { _, _ -> }, line: (SafeLine) -> Unit,
    ): TakeoverHooks {
        val app = context.applicationContext
        return TakeoverHooks(
            resilientAvailable = resilientAvailable,
            recorder = { recorderRead(service) },
            callRead = {
                val s = CallActivity.readDetailed(app)
                CallRead.of(s.telecomInCall, s.telephonyNotIdle)
            },
            // Unreadable mode counts as "not the built-in one": no takeover (the Shizuku host is carved out, BabApps #494).
            shizukuHost = { !RecorderBackend.isStandaloneMode(app) },
            appCallRecording = { VoipRecordingCoordinator.isRecording },
            ask = { pcm, ctl, src, rate, ch, token -> ask(service, pcm, ctl, src, rate, ch, token) },
            stopRecorder = {
                BoundedCall.run(BoundedName.TAKEOVER_STOP, TakeoverThresholds.STOP_BOUND_MS) { service.stopHandoff() }
            },
            source = source,
            token = TakeoverToken.next(SystemClock.elapsedRealtime()),
            countState = { TakeoverCallState.state(SystemClock.elapsedRealtime()) },
            shapeReference = { part1 -> ShapeReference.choose(part1, CaptureShapeStore.read(app), routeClassNow(app), CaptureShapeStore.fingerprintHash()) },
            routeNow = { routeClassNow(app) },
            part1Route = part1Route,
            referenceForRoute = { route -> ShapeReference.choose(CaptureShape.UNKNOWN, CaptureShapeStore.read(app), route, CaptureShapeStore.fingerprintHash()) },
            // Only the log says "resumed" here. The user is told ONCE, at the end of the call, for every gap of it (r3 H3: GapStatement), because a
            // statement made at the gate could not cover a gap later in the stream or a call that ended before the gate passed.
            resumed = { gapMs, proven -> line(SafeLine.of(MiscLines.CONT_STARTED, TakeoverLog.n(gapMs), Arg.flag(proven))) },
            recorderTrace = {
                (BoundedCall.run(BoundedName.TAKEOVER_TRACE, TRACE_READ_MS) { service.diagnosticDump(TakeoverTrace.DUMP_KEY, null) } as? BoundedResult.Done)?.value
            },
            line = line,
            onGate = onGate,
        )
    }

    /** Alive and at API level 3 or more (the one with `takeOverCapture`, slot first+49). An unreadable level is OLD (no takeover), never OK. */
    private fun recorderRead(service: IRecorderService): RecorderRead {
        if (!runCatching { service.asBinder().isBinderAlive }.getOrDefault(false)) return RecorderRead.DOWN
        val level = (BoundedCall.run(BoundedName.RECORDER_LEVEL, LEVEL_READ_MS) { RecorderApiLevel.of(service) {} } as? BoundedResult.Done)?.value ?: 0
        return if (level >= TakeoverThresholds.MIN_RECORDER_LEVEL) RecorderRead.OK else RecorderRead.OLD
    }

    /** `takeOverCapture` through a bounded call; null on a timeout, a throw or no answer (UNKNOWN to the caller). */
    private fun ask(service: IRecorderService, pcm: ParcelFileDescriptor, ctl: ParcelFileDescriptor, source: String, rate: Int, channels: Int, token: Long): String? =
        (BoundedCall.run(BoundedName.TAKEOVER_ASK, TakeoverThresholds.ASK_BOUND_MS) { service.takeOverCapture(pcm, ctl, source, rate, channels, token) } as? BoundedResult.Done)?.value

    /** The call's route as a class, or null when it cannot be told (then a stored shape is never used or written). */
    fun routeClassNow(context: Context): RouteClass? = when (CallAudioRoute.read(context)) {
        CallAudioRoute.PHONE -> RouteClass.BUILTIN
        CallAudioRoute.WIRED_HEADSET -> RouteClass.WIRED
        CallAudioRoute.BLUETOOTH, CallAudioRoute.BLE_AUDIO -> RouteClass.BLUETOOTH
        CallAudioRoute.UNKNOWN -> null
    }

    private const val TRACE_READ_MS = 1_000L
    private const val LEVEL_READ_MS = 1_000L
}

/** The phone's last known carrier VOICE_CALL shape, in the per-phone health prefs (`capture_shape_voice_call`, design §3.5a). */
object CaptureShapeStore {
    fun read(context: Context): StoredShape? = runCatching { SetupHealthStore(context).captureShape() }.getOrNull()

    /**
     * Stores the shape of a FINISHED carrier VOICE_CALL recording when it is known and the route is known; one `apply()` beside the health
     * write, on the service's finish path (never a UI callback), so the read of the encoder's shape adds no main-thread work.
     */
    fun noteFinish(context: Context, shape: CaptureShape, route: RouteClass?, atMillis: Long) {
        route ?: return
        val value = StoredShape.forFinish(shape, route, fingerprintHash(), atMillis) ?: return
        runCatching { SetupHealthStore(context).recordCaptureShape(value) }
    }

    /** A short hash of the build fingerprint: an OS update changes it, so a stored shape from before is not trusted. */
    fun fingerprintHash(): String =
        MessageDigest.getInstance("SHA-256").digest(Build.FINGERPRINT.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
}
