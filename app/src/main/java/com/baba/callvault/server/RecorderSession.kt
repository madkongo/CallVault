/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioMuxer
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.integrations.scrcpy.ScrcpyClient
import com.baba.callvault.integrations.scrcpy.ScrcpyConfig
import com.baba.callvault.utils.AppLogger
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * CallVault Plan 5 — PRODUCTION single recording session run by the privileged daemon.
 *
 * Owns ONE scrcpy capture pipeline: scrcpy-server child + a CLIENT [LocalSocket] (scrcpy serves the
 * abstract socket via tunnel_forward=true; we connect with retry — NOT a LocalServerSocket, which
 * collides → "Address already in use", the spike's 0b dry-run bug) + [ScrcpyClient] → [ScrcpyAudioMuxer]
 * into the APP-provided output fd.
 *
 * Ported from the proven spike (persistserver/AudioCaptureDaemon.runCapture/onShutdown) and mirrors
 * the production [com.baba.callvault.services.recording.AudioRecordingEngine] start/release
 * ordering. The ONE production difference vs the engine: the daemon muxes into a binder-delivered fd
 * (the APP made the SAF file + pfd) instead of opening its own FileOutputStream.
 *
 * Not thread-safe by itself; [RecorderServer] guards start/stop with an AtomicBoolean and serialises
 * lifecycle calls onto a single worker thread.
 */
internal class RecorderSession(
    private val source: ScrcpyAudioSource,
    private val codec: ScrcpyAudioCodec,
    private val bitRate: Int,
    /** The daemon's received fd copy. Muxer writes through it; closed by [stop] after muxer.close(). */
    private val outFd: ParcelFileDescriptor,
    private val scrcpyJarPath: String,
    /** This capture's number in the recorder, carried by its finish line (BabApps #432). */
    private val finishId: Long = 0L,
    /** The AAC sample journal (G02-E §2b); None for Opus, an old app or no journal file. */
    private val journal: com.baba.callvault.media.journal.JournalSink = com.baba.callvault.media.journal.JournalSink.None,
) : RecordingSession {

    /** Set by [stop] once it has decided (BabApps #432, §2e): null while not stopped or still undecided. */
    @Volatile private var finishReading: com.baba.callvault.server.encoder.FinishLine.Reading? = null

    override fun finishLine(): String {
        val r = finishReading ?: return com.baba.callvault.server.encoder.FinishLine.line(finishId, com.baba.callvault.server.encoder.FinishLine.State.UNFINALISED, null, null)
        return com.baba.callvault.server.encoder.FinishLine.line(r.id, r.state, r.muxOk, r.eosOk)
    }

    override fun captureDiagnostics(): String = finishLine()

    private companion object {
    /** Absolute path, so the binary cannot be picked from a PATH we do not control. */
    private const val PKILL = "/system/bin/pkill"

        private const val TAG = "CV:RecorderServer"

        /** scrcpy-server main-class needle, used to pkill stale servers locally (NOT over ADB). */
        private const val SERVER_MAIN_CLASS_NEEDLE = "com.genymobile.scrcpy.Server"

        /** Grace given to the scrcpy child to flush its final audio frame after destroy(). */
        private const val PROCESS_STOP_GRACE_MS = 2000L

        /** Brief wait for the read thread to drain late bytes during stop (mirrors engine release()). */
        private const val READ_DRAIN_WAIT_MS = 2000L

        /** scrcpy creates its abstract socket on startup; retry-connect until ready (mirrors launcher).
         *  Fine 25 ms granularity so we attach the instant scrcpy serves the socket — shaving up to
         *  ~75 ms of dead wait off every recording's first audio (count kept high for the same ~6 s cap). */
        private const val SOCKET_RETRY_COUNT = 240
        private const val SOCKET_RETRY_DELAY_MS = 25L
    }

    @Volatile private var scrcpyProcess: java.lang.Process? = null
    @Volatile private var clientConnection: LocalSocket? = null
    @Volatile private var muxer: ScrcpyAudioMuxer? = null
    @Volatile private var scrcpyClient: ScrcpyClient? = null
    @Volatile private var readThread: Thread? = null

    /**
     * Launches the scrcpy child, connects the client socket, and starts parsing → muxing on a
     * dedicated read thread. Returns once the pipeline is running; the read thread blocks until EOF
     * or [stop]. Mirrors `ShellService.startRecording`/`AudioCaptureDaemon.runCapture` structure.
     *
     * @throws IOException if the scrcpy jar is missing or the abstract socket never becomes ready.
     */
    override fun start() {
        // Guard: a missing/empty jar would make app_process fail with ClassNotFound — surface it clearly.
        if (!File(scrcpyJarPath).exists()) {
            throw IOException("scrcpy jar missing at $scrcpyJarPath")
        }

        // Clear stale servers locally (we are already shell uid) — a leftover server holds the audio
        // source and makes our launch hang on audio init. Mirrors ScrcpyLauncher.killStaleServers,
        // run via Runtime.exec instead of over ADB.
        killStaleServersLocally()

        // scrcpy-server is the SOCKET SERVER (buildServerArgs sets tunnel_forward=true): it creates the
        // abstract socket "scrcpy_<scid>" and waits for a CLIENT. We are that client. Creating our OWN
        // LocalServerSocket would collide ("Address already in use") — the proven 0b dry-run bug.
        val scid = ScrcpyConfig.getRandomSocketName()
        val fullSocketName = ScrcpyConfig.SERVER_SOCKET_NAME_PREFIX + scid

        // 1. Output muxer over the APP-provided fd (the app made the SAF file + pfd and passed it over
        // binder; the privileged daemon writes through it). "recording" is just the log display name.
        val audioMuxer = ScrcpyAudioMuxer(outFd.fileDescriptor, "recording", journal = journal)
        muxer = audioMuxer

        // 2. Launch scrcpy-server child (shell→shell, NOT over ADB). CLASSPATH = the extracted scrcpy bin.
        val serverArgs = ScrcpyConfig.buildServerArgs(scid, source, codec, bitRate)
        val launchCommand = mutableListOf("app_process", "/", ScrcpyConfig.SERVER_MAIN_CLASS)
        launchCommand.addAll(serverArgs)
        AppLogger.i(TAG, "Launching scrcpy child: CLASSPATH=$scrcpyJarPath ${launchCommand.joinToString(" ")}")

        val process = ChildEnv.of(ProcessBuilder(launchCommand)).apply {
            environment()["CLASSPATH"] = scrcpyJarPath
            redirectErrorStream(true)
        }.start()
        scrcpyProcess = process
        ScrcpyChildren.add(process)

        // 3. Drain the child's stdout on a daemon thread (REQUIRED — mirrors ShellService's log
        // consumer; an undrained pipe back-pressures and stalls the child).
        Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { AppLogger.i(TAG, "[scrcpy-server] $it") }
            }
        }.apply { isDaemon = true; name = "scrcpy-stdout" }.start()

        // 4. Connect to scrcpy's abstract socket as a CLIENT, retrying until scrcpy creates it
        // (mirrors ScrcpyLauncher's retry-open loop — scrcpy serves the socket only once audio init starts).
        val conn = connectWithRetry(fullSocketName)
        clientConnection = conn
        AppLogger.i(TAG, "Connected to scrcpy abstract socket '$fullSocketName'")

        // 5. Parse → mux. ScrcpyClient.start() blocks until EOF/stop; the listener initialises the muxer
        // on metadata and writes each parsed packet (the EXACT pattern from AudioRecordingEngine /
        // AudioCaptureDaemon). ScrcpyClient keeps its "CV:ScrcpyClient: Packet:" logging internally.
        val client = ScrcpyClient(
            input = conn.inputStream,
            expectedCodec = codec,
            listener = object : ScrcpyClient.AudioPacketListener {
                override fun onMetadataReceived(streamCodec: ScrcpyAudioCodec) {
                    AppLogger.i(TAG, "Stream metadata: codec=${streamCodec.cliKey} — initialising muxer")
                    audioMuxer.initialize(streamCodec)
                }

                override fun onAudioPacket(packet: ScrcpyClient.AudioPacket) {
                    audioMuxer.writePacket(packet, codec)
                }

                override fun onStreamEnd(error: String?) {
                    if (error == null) {
                        AppLogger.i(TAG, "Stream ended cleanly (EOF)")
                    } else {
                        AppLogger.w(TAG, "Stream ended with error: $error")
                    }
                }
            }
        )
        scrcpyClient = client

        // Run the blocking parse loop on its own thread so start() returns to the binder worker.
        readThread = Thread {
            runCatching { client.start() }
                .onFailure { AppLogger.w(TAG, "Capture read loop ended: ${it.message}") }
        }.apply { isDaemon = true; name = "scrcpy-read" }.also { it.start() }
    }

    /**
     * Tears the session down. Order mirrors `ShellService.stopRecording` / `AudioCaptureDaemon.onShutdown`
     * / `AudioRecordingEngine.release`: stop the client → destroy the scrcpy child with grace → wait the
     * read thread briefly for late bytes → close the muxer (writes the container trailer) → close the
     * socket → close the daemon's received outFd copy → pkill stale. Best-effort throughout. Idempotent
     * (the caller's AtomicBoolean ensures one invocation; each step is independently guarded anyway).
     */
    override fun stop() {
        AppLogger.i(TAG, "Stopping recording session")

        // Stop the parser loop first so it releases the socket read.
        runCatching { scrcpyClient?.stop() }

        // Destroy the scrcpy child and give it a moment to flush its final audio frame.
        runCatching { scrcpyProcess?.destroy() }
        runCatching { scrcpyProcess?.waitFor(PROCESS_STOP_GRACE_MS, TimeUnit.MILLISECONDS) }
        scrcpyProcess?.let { ScrcpyChildren.removeIfDead(it) }

        // Wait briefly for the read thread to drain any late bytes before we finalise the muxer.
        runCatching { readThread?.join(READ_DRAIN_WAIT_MS) }
        if (readThread?.isAlive == true) {
            // Still inside a read (N2-058): closing the socket unblocks it. Only after it has left may the muxer be finished:
            // MediaMuxer is not thread-safe, and stop() under a writeSampleData loses the trailer or crashes the recorder.
            runCatching { clientConnection?.close() }
            runCatching { readThread?.join(READ_DRAIN_WAIT_MS) }
        }
        val readEnded = readThread?.isAlive != true
        val m = muxer
        if (!readEnded) {
            AppLogger.e(TAG, "scrcpy read thread still running after the socket was closed; finishing the muxer anyway (its writes are locked out once closed)")
        }
        // Close the muxer LAST among writers — MediaMuxer.stop() writes the container trailer, without which the file is
        // structurally incomplete and may not play. Closed even when the read thread outlived the socket close (round 2, L1): close()
        // and writePacket() share one lock, and a closed muxer drops every later packet, so there is no write after close and no
        // leaked muxer or descriptor in this long-lived recorder.
        runCatching { m?.close() }
        runCatching { clientConnection?.close() }
        // Close the daemon's OWN received pfd copy. The app closes its own copy separately (proven: the
        // pfd survives the binder hop as an independent fd per process).
        runCatching { outFd.close() }
        // FINALISED when the muxer's stop returned; eos=ok only when the read thread had ended, so a stream cut under a live read
        // is never confirmed (BabApps #432, §2e).
        val muxOk = m?.stopOk
        finishReading = com.baba.callvault.server.encoder.FinishLine.Reading(
            finishId,
            if (muxOk == true) com.baba.callvault.server.encoder.FinishLine.State.FINALISED else com.baba.callvault.server.encoder.FinishLine.State.FAILED,
            muxOk, readEnded,
        )

        // Clear any lingering server so it doesn't hold the audio source for the next run.
        killStaleServersLocally()
        AppLogger.i(TAG, "Recording session stopped")
    }

    /** Connects a CLIENT [LocalSocket] to the abstract [name] with retry until scrcpy serves it. */
    private fun connectWithRetry(name: String): LocalSocket {
        val address = LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT)
        var tries = 0
        while (tries < SOCKET_RETRY_COUNT) {
            val connected = runCatching {
                LocalSocket().also { it.connect(address) }
            }.getOrNull()
            if (connected != null) {
                AppLogger.d(TAG, "Connected to '$name' after $tries retries")
                return connected
            }
            tries++
            Thread.sleep(SOCKET_RETRY_DELAY_MS)
        }
        throw IOException("scrcpy socket never became ready: $name")
    }

    /**
     * Kills stale scrcpy-server processes LOCALLY via [Runtime.exec] (we are already shell uid, so no
     * ADB needed). Mirrors `ScrcpyLauncher.killStaleServers` semantics. Best-effort.
     */
    private fun killStaleServersLocally() {
        runCatching {
            // Absolute path so the lookup cannot go through PATH. This whole call is best-effort
            // (wrapped in runCatching), so a ROM without it degrades exactly as one without pkill
            // on PATH already does: stale-server cleanup no-ops.
            val p = ChildEnv.of(ProcessBuilder(PKILL, "-f", SERVER_MAIN_CLASS_NEEDLE)).start()
            p.waitFor(2, TimeUnit.SECONDS)
            AppLogger.d(TAG, "pkill stale scrcpy-server done (exit=${runCatching { p.exitValue() }.getOrNull()})")
        }.onFailure { AppLogger.w(TAG, "killStaleServersLocally failed: ${it.message}") }
    }
}
