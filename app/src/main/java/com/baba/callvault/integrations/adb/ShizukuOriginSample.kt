/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.server.ShizukuBackend
import java.util.concurrent.atomic.AtomicReference

/** Chooses what to read and whether to read at all (W3-G13 §4.3, sample step 1). */
internal object ShizukuOriginSample {

    /**
     * @param serverUid the running server's uid (0 = root: shell cannot read its environ, and it is not an adbd child, so it should
     *   survive the restart); null when unreadable, which is read WITH the cap, never skipped. A binder call, so it is asked only
     *   AFTER the call check: a ringing call never waits on it.
     * @param callBlock non-null when a call or recording is up (or its state cannot be read): no ADB work beyond the restart itself.
     */
    fun sample(
        serverUid: () -> Int?,
        callBlock: () -> CallBlock?,
        dirs: () -> List<String>,
        read: (List<String>) -> ShizukuOrigin,
    ): ShizukuOrigin {
        val block = try { callBlock() } catch (e: Exception) { CallBlock.UNREADABLE }
        if (block == CallBlock.UNREADABLE) return ShizukuOrigin.Unknown(OriginWhy.CALL_UNREADABLE)
        if (block != null) return ShizukuOrigin.Unknown(OriginWhy.CALL)
        val uid = try { serverUid() } catch (e: Exception) { null }
        if (uid == 0) return ShizukuOrigin.Unknown(OriginWhy.ROOT_SERVER)
        val candidates = try { dirs() } catch (e: Exception) { return ShizukuOrigin.Unknown(OriginWhy.CANDIDATES_FAILED, e) }
        if (candidates.isEmpty()) return ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES)
        return try { read(candidates) } catch (e: Exception) { ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER, e) }
    }

    /**
     * The real sample, taken before the restart, over the connection the operation already holds only (never `ensureConnected`,
     * `asAdbUser` or a Wireless-debugging toggle). The arm and the disarm hold the ADB lock and a connection; the USB-config caller
     * connects first for this reason (UsbDefaultConfig.setViaShell). Off the main thread: it waits at most [ShizukuServerOrigin.READ_CAP_MS].
     */
    fun forContext(context: Context): ShizukuOrigin = sample(
        serverUid = { ShizukuBackend.probe().uid },
        callBlock = { CallBlockReason.nowInLock(context) },
        dirs = { ShizukuBackend.managerInstalls(context).mapNotNull { ShizukuStarterPaths.installDirOf(it.sourceDir) } },
    ) { dirs ->
        if (!AdbConnectionManager.getInstance(context).isConnected) ShizukuOrigin.Unknown(OriginWhy.NO_CONNECTION)
        else ShizukuServerOrigin.read(dirs) { cmd -> runOverOpenConnection(context, cmd) }
    }

    /** An opened shell: what it printed, and how to close it (closing unblocks a read that is stuck). */
    internal class OpenedShell(val input: java.io.InputStream, val close: () -> Unit)

    private fun runOverOpenConnection(context: Context, command: String): ShizukuServerOrigin.ShellAnswer =
        runShell(command, ShizukuServerOrigin.READ_CAP_MS) { cmd ->
            val s = AdbShell.openShell(context, cmd)
            OpenedShell(s.openInputStream()) { s.close() }
        }

    /**
     * Opens a shell with [open] ON THE CALLING THREAD, then reads all of it within [capMs] on the bounded worker, and says WHY when
     * there is no text. The caller holds the ADB lease or lock (arm, disarm, USB-config); the open runs where it holds them and never
     * on a worker that does not (2026-12-03: SHELL_OPEN_FAILED in 3 of 3 runs when the open ran on `cv-shizuku-origin`). The open is
     * bounded by the connection manager's own open budget; the read by [capMs]. A failure carries the throwable for its class to be
     * logged (never its message).
     */
    internal fun runShell(command: String, capMs: Long, open: (String) -> OpenedShell): ShizukuServerOrigin.ShellAnswer {
        val shell = try { open(command) } catch (e: Exception) {
            return ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.SHELL_OPEN_FAILED, e)
        }
        val result = BoundedCall.run(
            BoundedName.ORIGIN_READ, capMs,
            onTimeout = { runCatching { shell.close() } },
        ) {
            val text = try { readUntilComplete(shell.input) } finally { runCatching { shell.close() } }
            text.takeIf { it.isNotEmpty() }
        }
        return when (result) {
            is BoundedResult.Done -> ShizukuServerOrigin.ShellAnswer.Text(result.value)
            BoundedResult.NoValue -> ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.EMPTY_OUTPUT)
            BoundedResult.TimedOut -> ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.TIMED_OUT)
            BoundedResult.Busy -> ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.BUSY)
            is BoundedResult.Threw -> ShizukuServerOrigin.ShellAnswer.Failed(OriginWhy.SHELL_READ_FAILED, result.error)
        }
    }

    /**
     * Reads until the end marker is in, or the stream ends. A read that throws AFTER the marker does not undo the answer; one that
     * throws before it is the caller's failure. Never waits for EOF once the answer is complete (see [ShizukuServerOrigin.isComplete]).
     */
    private fun readUntilComplete(input: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(READ_CHUNK)
        for (chunk in 0 until MAX_CHUNKS) { // bounded: the answer is a few hundred bytes; the cap and the stream close end it sooner
            val n = try { input.read(buffer) } catch (e: java.io.IOException) {
                if (ShizukuServerOrigin.isComplete(out.toString())) break
                throw e
            }
            if (n < 0) break
            out.write(buffer, 0, n)
            if (ShizukuServerOrigin.isComplete(out.toString())) break
        }
        return out.toString()
    }

    private const val READ_CHUNK = 1024
    private const val MAX_CHUNKS = 256
}
