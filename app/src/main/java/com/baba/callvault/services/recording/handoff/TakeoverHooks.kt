/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording.handoff

import android.os.ParcelFileDescriptor
import com.baba.callvault.utils.safelog.SafeLine

/**
 * What the engine gives the receiver so a SOURCE end can be taken over (G02-D2, BabApps #400, design W5-G02-D2 r3.1 §3.2). Everything that
 * reads a platform or a binder is a lambda the engine supplies, so the receiver stays Context-less and every read is the engine's bounded one.
 * Null (the default) means no takeover: today's end, byte for byte.
 */
class TakeoverHooks(
    /** The recorder: alive and new enough (`recorderApiLevel() >= 3`, slot first+49), down, or too old. An unreadable level is OLD, never OK. */
    val recorder: () -> RecorderRead,
    /** Resilient recording is available here: the very capability check the handoff itself passed (`ModeCapability.RESILIENT_RECORDING`), never an SDK test of ours. */
    val resilientAvailable: () -> Boolean,
    /** The call state, positive reads only (D-4). */
    val callRead: () -> CallRead,
    /** The recorder is the Shizuku-hosted one (carved out, BabApps #494). */
    val shizukuHost: () -> Boolean,
    /** An app (VoIP) call is being recorded: no second voice capture beside it. */
    val appCallRecording: () -> Boolean,
    /** `takeOverCapture` through a bounded call (4 s); null on a timeout, a throw or no answer. Never throws. */
    val ask: (pcmOut: ParcelFileDescriptor, ctlOut: ParcelFileDescriptor, source: String, rate: Int, channels: Int, token: Long) -> String?,
    /** `stopHandoff` through a bounded call (1 s). Never throws. */
    val stopRecorder: () -> Unit,
    val source: String,
    /** This call's token (unique across app restarts, never 0). */
    val token: Long,
    /** Whether the window being read may count (mute and hold read on change, never per window). */
    val countState: () -> CountState,
    /** The shape part 2 is held to, from part 1's own shape, the stored shape and the call's route (design §3.5a). */
    val shapeReference: (part1: CaptureShape) -> ShapeReference,
    /** The call's route class now, or null when it cannot be told (r3: a restore may be a route change, whose shape differs from part 1's). */
    val routeNow: () -> RouteClass? = { null },
    /** The route class part 1 was recorded on, or null when unknown (r4: the takeover may open after a switch, so the route baseline is part 1's, not the takeover's start). */
    val part1Route: () -> RouteClass? = { null },
    /** The reference for [route]: the phone's stored shape for that route and this build, else [ShapeReference.NONE] (the whole-call rule alone). Never part 1's. */
    val referenceForRoute: (route: RouteClass?) -> ShapeReference = { ShapeReference.NONE },
    /** The both-sides gate passed: "Recording resumed after a gap of N s". */
    val resumed: (gapMs: Long, shapeProven: Boolean) -> Unit,
    /** The recorder's own takeover trace (`diagnosticDump("takeover_trace")`), read once when a takeover ends; null when unreadable. */
    val recorderTrace: () -> String?,
    /** An always-on line (the call-end log). */
    val line: (SafeLine) -> Unit,
    /**
     * A both-sides gate verdict, told to the call's route (G02-D3 r4): the second argument is true for the FAR-ONLY gate that follows a change of the far source (a Fail there is the route's
     * to act on: back to VOICE_CALL's far, forward barred), false for the segment's first check. Never throws into the relay thread; the default hears nothing.
     */
    val onGate: (GateVerdict, Boolean) -> Unit = { _, _ -> },
)
