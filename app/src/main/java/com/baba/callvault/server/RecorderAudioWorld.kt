/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Everything the recorder's #393 code reads from the phone's audio, in one place (G02-D3 round 4): the loopback sink, the live player uids, the clock, the mix state, the release
 * proof, the call mode and the VOICE_CALL record of a K1 takeover. Production leaves every member at its real default (nothing here changes what a phone does). A test sets the
 * members it fakes, so a whole call (probe, K1, composite, feed) runs through the REAL recorder entry with fake audio underneath. Members are volatile: set before the call, read on
 * the recorder's binder and capture threads.
 */
internal class RecorderAudioWorld {
    @Volatile var sinkOpen: () -> SinkSource? = AndroidSinkSource::open
    @Volatile var playerUids: () -> List<Int>? = VcPlayerUids::readBounded
    @Volatile var nowMs: () -> Long = android.os.SystemClock::elapsedRealtime
    @Volatile var boottimeNanos: () -> Long = android.os.SystemClock::elapsedRealtimeNanos

    /** null = the real policy's own state (armed? late start?). */
    @Volatile var mixState: (() -> MixState)? = null

    /** null = the real release proof (`dumpsys`). */
    @Volatile var proof: ((Set<Int>, () -> Boolean) -> ProofResult)? = null

    /** null = the audio service's own mode read. */
    @Volatile var mode: (() -> ModeRead)? = null

    /** null = a real stereo VOICE_CALL AudioRecord at the asked rate. */
    @Volatile var openVoiceCall: ((Int) -> OpenResult)? = null

    /** null = the real sink reader thread (`cv-sink-read`). */
    @Volatile var sinkHost: ((Int) -> SinkHost)? = null

    /** null = the pipe's own stream (`AutoCloseOutputStream`). */
    @Volatile var outputOf: ((android.os.ParcelFileDescriptor) -> java.io.OutputStream)? = null
}
