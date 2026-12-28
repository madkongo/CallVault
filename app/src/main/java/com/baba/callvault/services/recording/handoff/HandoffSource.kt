/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.handoff

import android.media.AudioFormat
import android.media.AudioRecord
import com.baba.callvault.integrations.scrcpy.androidAudioSourceForKey
import com.baba.callvault.server.BinderDelivery
import com.baba.callvault.server.CaptureAudit
import com.baba.callvault.server.HostAudioRecord
import com.baba.callvault.utils.AppLogger

/**
 * DAEMON-side half of "Resilient recording": creates the privileged capture and hands it to the app.
 *
 * Only the shell-uid daemon can open `VOICE_CALL`, so the `AudioRecord` must be created here. What it
 * hands over is the capture ITSELF, not the audio: the native `IAudioRecord` binder (whose refcount is
 * what keeps the track alive) plus the control-block ashmem fd holding the ring buffer. Once the app
 * holds its own ref to that binder, killing this daemon does not stop the capture — the app keeps
 * draining the ring and encoding locally. That is the entire point of the feature.
 *
 * Counterpart: [HandoffReceiver] in the app process.
 */
object HandoffSource {
    private const val T = "CV:HandoffSource"

    private const val DEFAULT_SAMPLE_RATE = 48_000

    /**
     * Ring size multiplier over the minimum buffer, matching `DirectAudioRecorderSession`. We advance
     * `mFront` manually without the ClientProxy's futex wake, so a ring small enough to fill makes the
     * server stall → periodic micro-gaps (choppy audio). A large ring never fills under our drain.
     */
    private const val BUFFER_FACTOR = 4

    /**
     * The daemon's own reference to the delivered track. Held so the native track cannot be torn down
     * between creation and the app taking its own ref; released by [releaseHeld] at call end.
     */
    private val heldRecordRef = java.util.concurrent.atomic.AtomicReference<AudioRecord?>(null)
    private var heldRecord: AudioRecord?
        get() = heldRecordRef.get()
        set(value) { heldRecordRef.set(value) }

    /**
     * Told the audio session id of every record a delivery opened (G02-D2, design §3.3): the recorder's takeover state keeps them, so
     * the release proof knows which inputs must be gone. Set once by the recorder; null in the app process.
     */
    @Volatile var onSessionOpened: ((Int) -> Unit)? = null

    /** Ledger id for [heldRecord], so the open and the release name the same capture. */
    @Volatile private var heldAuditId: Int = 0

    /**
     * The host-side proxy of the extracted native `IAudioRecord`. `AudioRecord.release()` does not drop
     * the extra strong binder ref that `nativeExtractBinder` took, so the input stays registered with the
     * audio policy until this proxy is collected (BabApps item 94, items 81: other apps record silence
     * after a call). Kept here so [releaseHeld] can drop it and check that it is really gone.
     */
    @Volatile private var heldBinder: android.os.IBinder? = null

    /**
     * Creates the privileged capture for [sourceCliKey] and delivers the `IAudioRecord` binder + cblk fd
     * to the app's provider at [authority]. Returns true once the app has been handed the capture.
     *
     * For voice-call we try STEREO first — that reliably yields BOTH directions (uplink on one channel,
     * the remote party's downlink on the other) — and fall back to mono. The ACTUAL channel count and
     * frame count are part of the delivery, so the receiver adapts to whatever the device gave us.
     */
    /**
     * @param startTrack when false the track is handed over **stopped**, for the app to start itself.
     *   That is the Track A shape: capture permission is checked at creation, so a track created once
     *   by the privileged daemon may be run per call by the app with no daemon alive. A track left
     *   *started* across a call boundary is useless — the vendor HAL pins its use-case at
     *   `start_input_stream()` and it stays silent for the whole call (measured), so "held" has to mean
     *   "held stopped".
     */
    internal fun deliverToApp(
        authority: String,
        sourceCliKey: String,
        sampleRate: Int,
        preferredChannels: Int,
        startTrack: Boolean = true,
        report: RearmReport? = null,
    ): Boolean = runCatching {
        // A second delivery for the same call is a mid-call re-arm after the first track was torn
        // down. `heldRecord = record` below would otherwise overwrite the old reference and drop it on
        // the floor — leaking the AudioRecord AND stranding its microphone app-op, which is the exact
        // defect this whole investigation is about. Let go of the old one first, and audit it.
        if (heldRecord != null) {
            AppLogger.i(T, "deliver: releasing the previous held record before re-arming")
            report?.previousSession = runCatching { heldRecord?.audioSessionId }.getOrNull() ?: 0
            val released = releaseHeldChecked(false)
            report?.oldReleased = released
            if (!released) return@runCatching false
        }
        val rate = if (sampleRate > 0) sampleRate else DEFAULT_SAMPLE_RATE
        val source = androidAudioSourceForKey(sourceCliKey)
            ?: run { AppLogger.w(T, "deliver: source '$sourceCliKey' has no direct AudioSource"); return@runCatching false }

        var ar: AudioRecord? = null
        var channelCount = 1
        var minBuffer = 0
        val masks = if (preferredChannels >= 2)
            intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)
        else intArrayOf(AudioFormat.CHANNEL_IN_MONO)
        for (mask in masks) {
            val ch = if (mask == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
            val mb = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (mb <= 0) continue
            // Through the host's one opener: on vivo the public constructor crashes here, which is why Resilient
            // recording could never start on vivo (2026-09-28).
            val rec = HostAudioRecord.open(
                "handoff (source=$sourceCliKey, ch=$ch)", source, rate, mask, AudioFormat.ENCODING_PCM_16BIT, mb * BUFFER_FACTOR,
            )
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                ar = rec; channelCount = ch; minBuffer = mb; break
            }
            runCatching { rec?.release() }
        }
        val record = ar ?: run {
            AppLogger.w(T, "deliver: $sourceCliKey AudioRecord not initialized (stereo or mono)")
            return@runCatching false
        }
        AppLogger.i(T, "deliver: handoff source=$sourceCliKey capture channels=$channelCount rate=$rate startTrack=$startTrack")
        if (startTrack) {
            // Through the host's starter, like every other recorder-host capture: on Honor MagicOS 11 the first start
            // in a fresh recorder process crashes without an Application (#53), which sent each first call off the
            // handoff path (Honor BVL-N59, 2026-11-05).
            HostAudioRecord.start("handoff (source=$sourceCliKey, ch=$channelCount)", record)
            // Never hand over a record that did not start. Android can refuse the start while having
            // allowed the create (a Shizuku host presenting the wrong package did exactly that), and a
            // refused record produces no frames: the app would encode nothing and write an empty file
            // while every layer reported success. Returning false sends the engine down its fallback.
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                AppLogger.w(T, "deliver: $sourceCliKey record did not start (state=${record.recordingState}); not handing it over")
                runCatching { record.release() }
                return@runCatching false
            }
        } else AppLogger.i(T, "deliver: handing the track over STOPPED — the app will start it (Track A)")
        heldRecord = record
        runCatching {
            val id = record.audioSessionId
            report?.replacementSession = id
            onSessionOpened?.invoke(id)
        }
        generation++
        heldSinceMs = android.os.SystemClock.elapsedRealtime()
        heldAuditId = CaptureAudit.opened("handoff held record (source=$sourceCliKey, ch=$channelCount, rate=$rate)")

        // The native android::AudioRecord* lives in an obfuscation-proof-but-unnamed long field; pick the
        // one that actually points at a native AudioRecord rather than trusting a field name.
        val arPtr = record.javaClass.declaredFields
            .filter { it.type == java.lang.Long.TYPE }
            .mapNotNull { f -> f.isAccessible = true; runCatching { f.getLong(record) }.getOrNull() }
            .firstOrNull { it != 0L && AudioHandoffNative.nativeValidateArPtr(it) }
        if (arPtr == null) { AppLogger.w(T, "deliver: no native AudioRecord ptr"); return@runCatching false }

        val binder = AudioHandoffNative.nativeExtractBinder(arPtr)
            ?: run {
                AppLogger.w(T, "deliver: extractBinder null")
                // N2-055: said where the app's capture health reads it; the call records direct (the engine's fallback).
                runCatching { com.baba.callvault.server.CaptureRecoveryLog.current.note("handoff refused", "the capture's binder could not be read or failed the libbinder check; this call records direct") }
                return@runCatching false
            }

        heldBinder = binder

        // Authoritative ring frame count straight from the AudioRecord: the app-side drain wraps on it,
        // and it also IDENTIFIES the cblk ashmem region (whose byte size varies with the sample rate).
        val frameCount = runCatching { record.bufferSizeInFrames }.getOrDefault(0)
        AppLogger.i(T, "deliver: bufferSizeInFrames=$frameCount rate=$rate ch=$channelCount (minBuf=$minBuffer bytes)")

        val cblkPfd = runCatching {
            val fd = AudioHandoffNative.nativeFindCblkFd(frameCount)
            if (fd >= 0) android.os.ParcelFileDescriptor.adoptFd(fd) else null
        }.getOrNull()
        AppLogger.i(T, "deliver: extracted IAudioRecord ping=${runCatching { binder.pingBinder() }.getOrNull()} cblkFd=${cblkPfd?.fd} — delivering to app")

        report?.deliveryAttempted = true
        val reply = try {
            BinderDelivery.deliverHandoffToApp(binder, authority, cblkPfd, frameCount, rate, channelCount, report?.token)
        } finally {
            // The app received its own copy of the fd with the (synchronous) delivery. Ours is a dup made
            // by nativeFindCblkFd, and it used to be left for the garbage collector — so after one call the
            // host still held that call's dead control block, same frame count, and the next call's scan
            // could hand the app THAT one: "TRACK INVALIDATED" within milliseconds, 0 bytes, every second
            // call (Xiaomi Redmi Note 10 Pro, Android 13, 2026-09-27). Close it now.
            runCatching { cblkPfd?.close() }
                .onFailure { AppLogger.w(T, "deliver: could not close the host's copy of the cblk fd: ${it.message}") }
        }
        AppLogger.i(T, "deliver: BinderDelivery.deliverHandoffToApp reply=$reply")
        report?.reply = reply
        afterReply(reply, report)
    }.onFailure { AppLogger.e(T, "deliverToApp failed: ${it.message}", it) }.getOrDefault(false)

    /**
     * Counts every record taken as held, written only under the recorder's capture gate (where a delivery runs). The stray release
     * compares it between its two checks: a delivery in between is a new call's capture, which must not be released.
     */
    @Volatile var generation: Long = 0L
        private set

    internal fun setHeldRecordForTest(record: AudioRecord?) { heldRecord = record }

    /** True while the daemon holds a handoff record (a call's capture, or one armed ahead of it). */
    fun isHolding(): Boolean = heldRecord != null

    /** When [heldRecord] was set, for the log. */
    @Volatile private var heldSinceMs: Long = 0L

    /**
     * Releases the held record when there is one and says what was released and for how long it had been held; null when
     * none was held. For the stuck-microphone heal, which runs only with no call and no recording (GitHub #92).
     */
    fun releaseHeldDescribed(nowMs: Long = android.os.SystemClock.elapsedRealtime()): String? {
        if (heldRecord == null) return null
        val age = if (heldSinceMs > 0) "${(nowMs - heldSinceMs) / 1000} s" else "an unknown time"
        releaseHeld()
        return "held handoff record (held for $age)"
    }

    /**
     * Releases the daemon's own reference to the handed-off track. The app owns the capture after a
     * successful handoff, so this only frees the daemon's now-redundant hold. Idempotent.
     */
    fun releaseHeld(collectNow: Boolean = false) { releaseHeldChecked(collectNow) }

    private fun releaseHeldChecked(collectNow: Boolean): Boolean {
        // An atomic take-once (G02-D2, r3 §1a): a stop and a takeover can reach this together, and only one may release the record.
        val rec = heldRecordRef.getAndSet(null) ?: return false
        val id = heldAuditId
        heldAuditId = 0

        // Report what happened, not what was attempted. This used to announce "released" after two
        // runCatching blocks that swallowed everything — so a release that threw produced a log
        // indistinguishable from one that worked, on the single line that decides whether the
        // microphone was let go.
        runCatching { rec.stop() }
            .onFailure { AppLogger.w(T, "releaseHeld: stop() failed: ${it.message}") }
        val outcome = runCatching { rec.release() }
        CaptureAudit.released(id, outcome.exceptionOrNull())
        CaptureAudit.assertNoneLive("after releasing the handoff capture")

        // release() leaves the extracted IAudioRecord proxy alive, and with it the native record track
        // and its input. Drop it and collect off the caller's thread (this runs at call end, and a
        // gc + finalization pass must never delay it), then log whether the proxy really went.
        val weak = heldBinder?.let { java.lang.ref.WeakReference(it) }
        heldBinder = null
        if (weak != null && collectNow) {
            // A takeover proves the input gone right after this returns (G02-D2 fix): the collection is finished first, on this thread.
            logHostCollection(collector(weak))
        } else if (weak != null) {
            Thread {
                val freed = collector(weak)
                logHostCollection(freed)
            }.apply { isDaemon = true; name = "cv-handoff-host-release" }.start()
        }
        return outcome.isSuccess
    }

    /** Test seam: how the host proxy is collected. */
    @Volatile internal var collector: (java.lang.ref.WeakReference<*>) -> Boolean = { ProxyCollector.collect(it) }

    private fun logHostCollection(freed: Boolean) {
        if (freed) AppLogger.i(T, "releaseHeld: host proxy freed")
        else AppLogger.w(T, "releaseHeld: host proxy still reachable after gc — the input may stay open")
    }

    internal fun setHeldBinderForTest(binder: android.os.IBinder?) { heldBinder = binder }

    /**
     * Sweep M4: the app REFUSED the capture (it had no pending target, it was a duplicate, a rejected re-arm, an encoder that would
     * not open). Nobody drains it, so the microphone is let go now instead of staying held until a heal. An unknown reply (none
     * reached us) keeps today's hold: the app may be draining it. Returns whether the app has the capture.
     */
    internal fun afterReply(reply: BinderDelivery.HandoffReply, report: RearmReport? = null): Boolean = when (reply) {
        BinderDelivery.HandoffReply.ACCEPTED -> true
        BinderDelivery.HandoffReply.UNKNOWN -> false
        BinderDelivery.HandoffReply.REFUSED -> {
            val released = releaseHeldChecked(false)
            report?.replacementReleased = released
            if (report == null) com.baba.callvault.server.CaptureRecoveryLog.current.note(
                "handoff refused by the app", "held record released=$released",
            )
            AppLogger.w(T, "deliver: the app refused the handoff, released=$released")
            false
        }
    }

    /** Whether [cliKey] can be captured via a direct handoff AudioRecord (else use the daemon path). */
    fun supportsHandoff(cliKey: String): Boolean = androidAudioSourceForKey(cliKey) != null
}
