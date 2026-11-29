/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.system.storage.DocState
import com.baba.callvault.system.storage.DocumentProbe
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicInteger
import com.baba.callvault.integrations.adb.BoundedName

/**
 * The folder reads of a 2.5.1 original's repair (G02-E2; design §5c, E7): each one bounded on its own thread, and any timeout, throw
 * or provider doubt is UNKNOWN, never "gone" and never "fine". Nothing here writes to, or deletes from, the user's folder.
 */
object OriginalsIo {
    private const val TAG = "CV:RepairOriginals"
    /** The copy of the original into private storage (design §5c: 60 s, after the D13 space check). */
    const val COPY_CAP_MS = 60_000L
    /** One metadata question about a document. */
    const val META_CAP_MS = 5_000L
    private const val CHUNK = 64 * 1024

    /** Each bounded call has its own name, so a hung one never makes the next answer Busy; the scan stops after 3 timeouts. */
    private val seq = AtomicInteger()
    private fun slot() = seq.incrementAndGet().toString()
    private val debugLog: (SafeLine) -> Unit = { AppLogger.w(TAG, it.render()) }

    /** A header-only box walk of the document at [uri] (design §5c): CUT_OFF only for "MP4 without moov". */
    fun headerCheck(context: Context, uri: String, capMs: Long = RepairScan.OPEN_CAP_MS): RepairScan.Check {
        val r = BoundedCall.runWithResource(
            BoundedName.REPAIR_OPEN, capMs, debugLog, slot = slot(),
            open = { context.contentResolver.openFileDescriptor(Uri.parse(uri), "r") ?: throw IOException("no descriptor") },
            use = { pfd -> walk(FileInputStream(pfd.fileDescriptor).channel) },
        )
        return when (r) {
            is BoundedResult.Done -> if (r.value is Mp4BoxWalk.Result.CutOff) RepairScan.Check.CUT_OFF else RepairScan.Check.FINE
            BoundedResult.TimedOut -> RepairScan.Check.TIMED_OUT
            else -> RepairScan.Check.UNKNOWN
        }
    }

    /** The box walk over an open channel: positional reads only, the top-level headers (and at most the 1 MiB signature scan). */
    internal fun walk(channel: FileChannel): Mp4BoxWalk.Result {
        val length = channel.size()
        return Mp4BoxWalk.walk(length) { pos, buf, len ->
            var total = 0
            while (total < len) {
                val n = channel.read(ByteBuffer.wrap(buf, total, len - total), pos + total)
                if (n <= 0) break
                total += n
            }
            total
        }
    }

    /** The document's size: null when the provider says it is gone; a throw when it cannot say. */
    private fun size(context: Context, uri: Uri): Long? {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: throw IOException("no path"))
            return if (f.isFile) f.length() else throw IOException("a plain file that cannot be read now")
        }
        return when (DocumentProbe.stateOf(context, uri)) {
            DocState.MISSING -> null
            DocState.UNKNOWN -> throw IOException("the provider cannot say whether the document exists")
            DocState.PRESENT -> context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
                ?: throw IOException("the provider gave no size")
        }
    }

    /**
     * Copies the original at [uri] into the private [dest] when it is the document that was found ([expectedSize] bytes). Never reads a
     * document that is not on this device unless the user asked ([allowNonLocal]: the player's tap is the consent, design E7).
     */
    fun copyOriginal(context: Context, uri: String, expectedSize: Long, dest: File, allowNonLocal: Boolean): OriginalRepairRunner.Copy {
        if (!RepairScan.isLocal(uri) && !allowNonLocal) return OriginalRepairRunner.Copy.NOT_LOCAL
        val u = Uri.parse(uri)
        val sized = BoundedCall.run(BoundedName.REPAIR_SIZE, META_CAP_MS, debugLog, slot = slot()) { size(context, u) ?: -1L }
        val size = (sized as? BoundedResult.Done)?.value ?: return OriginalRepairRunner.Copy.UNKNOWN
        if (size < 0) return OriginalRepairRunner.Copy.GONE
        if (size != expectedSize) return OriginalRepairRunner.Copy.CHANGED
        dest.parentFile?.mkdirs()
        val copied = BoundedCall.runWithResource(
            BoundedName.REPAIR_COPY, COPY_CAP_MS, debugLog, slot = slot(),
            open = { context.contentResolver.openInputStream(u) ?: throw IOException("no stream") },
            use = { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(CHUNK)
                    var total = 0L
                    var n = input.read(buf)
                    while (n >= 0) {
                        if (Thread.currentThread().isInterrupted) throw IOException("the copy was given up")
                        out.write(buf, 0, n)
                        total += n
                        n = input.read(buf)
                    }
                    out.fd.sync()
                    total
                }
            },
        )
        if (copied is BoundedResult.Done && copied.value == expectedSize) return OriginalRepairRunner.Copy.COPIED
        dest.delete()
        return OriginalRepairRunner.Copy.UNKNOWN
    }

    /** The document's last-modified time, as the provider says it; null when it cannot say (then the mtime is no source). */
    fun documentModifiedMs(context: Context, uri: String): Long? {
        val u = Uri.parse(uri)
        val r = BoundedCall.run(BoundedName.REPAIR_MTIME, META_CAP_MS, debugLog, slot = slot()) {
            if (u.scheme == "file") File(u.path ?: return@run null).lastModified().takeIf { it > 0L }
            else context.contentResolver.query(u, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it > 0L } else null }
        }
        return (r as? BoundedResult.Done)?.value
    }
}
