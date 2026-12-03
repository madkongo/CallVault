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
        val candidates = try { dirs() } catch (e: Exception) { return ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER) }
        if (candidates.isEmpty()) return ShizukuOrigin.Unproven(OriginWhy.NO_CANDIDATES)
        return try { read(candidates) } catch (e: Exception) { ShizukuOrigin.Unknown(OriginWhy.NO_ANSWER) }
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

    private fun runOverOpenConnection(context: Context, command: String): String? {
        val stream = AtomicReference<io.github.muntashirakon.adb.AdbStream?>(null)
        val result = BoundedCall.run(
            BoundedName.ORIGIN_READ, ShizukuServerOrigin.READ_CAP_MS,
            onTimeout = { runCatching { stream.get()?.close() } },
        ) {
            val s = AdbShell.openShell(context, command)
            stream.set(s)
            s.use { String(it.openInputStream().readBytes()) }.takeIf { it.isNotEmpty() }
        }
        return (result as? BoundedResult.Done)?.value
    }
}
