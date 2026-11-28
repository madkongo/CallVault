/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Message
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * The messages between the app and the Drive copier process ([DriveCopyService]).
 *
 * Plain [Bundle]s over a Messenger rather than an AIDL interface: three calls, all request/response, and
 * nothing here may ever be confused with the recorder's own AIDL (whose transaction codes are positional).
 */
object DriveCopyProtocol {

    /** The copier's process suffix. Used by the Application to skip the app's own start-up there. */
    const val PROCESS_SUFFIX = ":drive"

    fun isCopierProcess(processName: String?): Boolean = processName?.endsWith(PROCESS_SUFFIX) == true

    const val MSG_LIST = 1
    const val MSG_COPY = 2

    /**
     * G16 §3.1 (BabApps #446): does ONE Drive document still exist? Opened in the copier, never in the app (C11, M11). The answer is
     * decided there from two readings at the open ([Presence]); the app only adds its own 15 s timeout per call.
     */
    const val MSG_PRESENCE = 3

    // Request keys
    const val K_FOLDER = "folder"
    const val K_SRC = "src"
    const val K_NAME = "name"
    const val K_MIME = "mime"
    const val K_SIZE = "size"
    const val K_EXISTING = "existing"
    const val K_EXISTING_SIZE = "existingSize"
    const val K_STAGING = "staging"
    const val K_LOOKUP = "lookup"
    const val K_URI = "uri"

    // Reply keys
    const val K_OK = "ok"
    const val K_ERROR = "error"
    const val K_NAMES = "names"
    const val K_URIS = "uris"
    const val K_SIZES = "sizes"
    const val K_KIND = "kind"
    const val K_RESULT_URI = "resultUri"
    const val K_BYTES = "bytes"
    const val K_TIMING_NAMES = "timingNames"
    const val K_TIMING_MS = "timingMs"

    const val K_PRESENCE = "presence"

    /** A failed MSG_LIST whose provider was still loading the folder: no listing at all, never an empty one (G01, G16 T3). */
    const val K_LOADING = "loading"

    const val KIND_COPIED = 0
    const val KIND_ALREADY = 1
    const val KIND_FAILED = 2

    /** What one folder listing returned, in the order the provider gave it. */
    class Listing(
        val names: List<String>,
        val uris: List<Uri>,
        val sizes: List<Long>,
        /** Each file's last-modified time, or -1 when the provider did not say. Empty from the copier protocol (additive, BabApps #431). */
        val lastModified: List<Long> = emptyList(),
        /** Each file's MIME type, or null when the provider did not say. Empty from the copier protocol (additive, G16-B). */
        val mimes: List<String?> = emptyList(),
    )

    /**
     * An empty reply to [request]: the same message kind, and the request's sequence number (`arg1`) echoed so
     * the app can tell which call it answers (review C15).
     */
    fun replyTo(request: Message): Message = Message.obtain(null, request.what).also { it.arg1 = request.arg1 }

    fun listRequest(folder: Uri) = Bundle().apply { putParcelable(K_FOLDER, folder) }

    /** The listing inside the reply itself: only under [DriveCopyHandler.TEST_SEND_LIST_INLINE] (drive3 test build). */
    fun listReply(listing: Listing) = Bundle().apply {
        putBoolean(K_OK, true)
        putStringArray(K_NAMES, listing.names.toTypedArray())
        putParcelableArrayList(K_URIS, ArrayList(listing.uris))
        putLongArray(K_SIZES, listing.sizes.toLongArray())
    }

    /**
     * The listing as a file in the app's cache folder, and a reply that carries only its path and counts.
     *
     * A Messenger reply travels through the binder, whose transaction buffer is about 1 MB shared by
     * everything in flight, and a one-way reply gets half of that. A Honor user's Drive folder of 1484 entries
     * made a 654 KB reply that never arrived (`TransactionTooLargeException`), and the app waited three
     * minutes for it. The copier process and the app share one uid and one cache folder, so a file is the
     * simplest carrier whose size does not matter. Chunked replies would need sequence numbers and a
     * partial-failure story; a file is written whole or the call fails with a reason.
     */
    fun listReplyViaFile(listing: Listing, dir: File): Bundle {
        dir.mkdirs()
        val file = File.createTempFile(LIST_FILE_PREFIX, ".bin", dir)
        try {
            file.outputStream().buffered().use { ListingCodec.write(listing.names, listing.uris.map { it.toString() }, listing.sizes, it) }
        } catch (t: Throwable) {
            file.delete()
            throw t
        }
        return Bundle().apply {
            putBoolean(K_OK, true)
            putString(K_LIST_FILE, file.absolutePath)
            putInt(K_COUNT, listing.names.size)
            putLong(K_LIST_BYTES, file.length())
        }
    }

    fun failureReply(reason: String) = Bundle().apply {
        putBoolean(K_OK, false)
        putString(K_ERROR, reason)
    }

    /** A failed listing; [loading] says the provider was still loading the folder (so nothing may be judged from it). */
    fun listFailureReply(reason: String, loading: Boolean) = failureReply(reason).apply { putBoolean(K_LOADING, loading) }

    /** Whether a failed list reply was the provider still loading the folder. */
    fun isLoadingReply(reply: Bundle): Boolean = !reply.getBoolean(K_OK) && reply.getBoolean(K_LOADING)

    /**
     * What the copier's open of one Drive document said (G16 §3.1). Only [GONE] can ever let a reference go, and the copier gives it
     * only for a FileNotFoundException read WITH a validated network; every other outcome, including that exception offline, is
     * [UNKNOWN]. (A timeout is the app's own reading and never crosses the wire.)
     */
    enum class Presence(val wire: Int) { GONE(0), PRESENT(1), UNKNOWN(2) }

    fun presenceRequest(uri: Uri) = Bundle().apply { putParcelable(K_URI, uri) }

    // ---- MSG_VERIFY (G16 §4.3, #294): is the Drive app's copy identical to the device file? ----

    /** G16-C: one move proof, read and hashed in the copier (C11, M11). */
    const val MSG_VERIFY = 4

    /**
     * G16-C round 4 (Q36): a cheap metadata check of ONE Drive document by its URI (never by name), in the copier: its size now, or
     * GONE (no row or FileNotFound with a validated network), or UNKNOWN. Retention's same-run confirmation before a phone-copy delete.
     */
    const val MSG_STAT = 5
    const val K_STAT_SIZE = "statSize"

    fun statRequest(uri: Uri) = Bundle().apply { putParcelable(K_URI, uri) }

    const val K_STAT_MTIME = "statMtime"

    fun statReply(answer: Presence, size: Long, mtime: Long = -1L) = Bundle().apply {
        putBoolean(K_OK, true)
        putInt(K_PRESENCE, answer.wire)
        putLong(K_STAT_SIZE, size)
        putLong(K_STAT_MTIME, mtime)
    }

    /** One metadata answer: presence, size and lastModified (-1 unknown). */
    data class Stat(val presence: Presence, val size: Long, val mtime: Long)

    /** A failed reply or an unknown value is UNKNOWN. */
    fun readStat(reply: Bundle): Stat = Stat(readPresence(reply), reply.getLong(K_STAT_SIZE, -1L), reply.getLong(K_STAT_MTIME, -1L))
    const val K_EXPECTED_SIZE = "expectedSize"
    const val K_EXPECTED_KEY = "expectedKey"
    const val K_MODE = "mode"
    const val K_VERIFY = "verify"
    const val K_UNSEEKABLE = "unseekable"
    const val K_BYTES_READ = "bytesRead"
    const val K_MS = "ms"

    /**
     * How a proof reads the Drive copy (M1c). STREAMED: the first and last 64 KB, compared by G01's content key. DOWNLOADED: the whole
     * stream, compared by its SHA-256 (middle-of-file damage is caught too, M1d). Device run 5 decides which the provider needs; until it
     * is measured the stricter one is shipped ([PROOF_MODE], the design's "no reading -> DOWNLOADED").
     */
    enum class ProofMode { STREAMED, DOWNLOADED }

    /** G16 §4.3 / C6: DOWNLOADED until device run 5 measures the provider (coordinator's run; flip only on a measurement). */
    val PROOF_MODE = ProofMode.DOWNLOADED

    /**
     * A proof's answer. Only [VERIFIED] lets a device copy go, and only after the app's own re-read; [DIFFERENT] needs a seekable regular
     * descriptor whose size or key differs; [GONE] a FileNotFound with a validated network; everything else is [UNKNOWN] (with
     * [VerifyReply.unseekable] when the descriptor was not a regular file or had no size, M1b).
     */
    enum class Verify(val wire: Int) { VERIFIED(0), DIFFERENT(1), GONE(2), UNKNOWN(3) }

    data class VerifyRequest(val uri: Uri, val expectedSize: Long, val expectedKey: String, val mode: ProofMode)

    data class VerifyReply(val answer: Verify, val unseekable: Boolean, val bytesRead: Long, val ms: Long)

    fun verifyRequest(r: VerifyRequest) = Bundle().apply {
        putParcelable(K_URI, r.uri)
        putLong(K_EXPECTED_SIZE, r.expectedSize)
        putString(K_EXPECTED_KEY, r.expectedKey)
        putString(K_MODE, r.mode.name)
    }

    fun readVerifyRequest(b: Bundle): VerifyRequest? {
        @Suppress("DEPRECATION")
        val uri = b.getParcelable<Uri>(K_URI) ?: return null
        val key = b.getString(K_EXPECTED_KEY) ?: return null
        val mode = ProofMode.entries.firstOrNull { it.name == b.getString(K_MODE) } ?: return null
        val size = b.getLong(K_EXPECTED_SIZE, -1L).takeIf { it > 0L } ?: return null
        return VerifyRequest(uri, size, key, mode)
    }

    fun verifyReply(answer: Verify, bytesRead: Long, ms: Long, unseekable: Boolean = false) = Bundle().apply {
        putBoolean(K_OK, true)
        putInt(K_VERIFY, answer.wire)
        putBoolean(K_UNSEEKABLE, unseekable)
        putLong(K_BYTES_READ, bytesRead)
        putLong(K_MS, ms)
    }

    /** A failed reply, or a value this build does not know, is [Verify.UNKNOWN]. */
    fun readVerifyReply(reply: Bundle): VerifyReply {
        if (!reply.getBoolean(K_OK)) return VerifyReply(Verify.UNKNOWN, false, 0L, 0L)
        val answer = Verify.entries.firstOrNull { it.wire == reply.getInt(K_VERIFY, Verify.UNKNOWN.wire) } ?: Verify.UNKNOWN
        return VerifyReply(answer, reply.getBoolean(K_UNSEEKABLE), reply.getLong(K_BYTES_READ), reply.getLong(K_MS))
    }

    fun presenceReply(answer: Presence) = Bundle().apply {
        putBoolean(K_OK, true)
        putInt(K_PRESENCE, answer.wire)
    }

    /** The answer a presence reply carries; a failed reply, or any value this build does not know, is [Presence.UNKNOWN]. */
    fun readPresence(reply: Bundle): Presence {
        if (!reply.getBoolean(K_OK)) return Presence.UNKNOWN
        val wire = reply.getInt(K_PRESENCE, Presence.UNKNOWN.wire)
        return Presence.entries.firstOrNull { it.wire == wire } ?: Presence.UNKNOWN
    }

    /** The reason sent instead of a reply the binder would not carry; says how big it was. */
    fun tooLargeReason(entries: Int, bytes: Int, cause: String): String =
        "reply too large: $entries entries, $bytes bytes ($cause)"

    const val K_LIST_FILE = "listFile"
    const val K_COUNT = "count"
    const val K_LIST_BYTES = "listBytes"
    const val LIST_FILE_PREFIX = "drive-list-"

    /** The listing a reply carries (inline or in a file), or null with the reason it could not be read. */
    @Suppress("DEPRECATION")
    fun readListingWithReason(reply: Bundle): Pair<Listing?, String?> {
        if (!reply.getBoolean(K_OK)) return null to readError(reply)
        val path = reply.getString(K_LIST_FILE)
        if (path != null) {
            val file = File(path)
            return try {
                val (names, uris, sizes) = file.inputStream().buffered().use { ListingCodec.read(it) }
                val expected = reply.getInt(K_COUNT, -1)
                if (expected >= 0 && expected != names.size) {
                    null to "the list file held ${names.size} entries, the reply said $expected"
                } else {
                    Listing(names, uris.map { Uri.parse(it) }, sizes) to null
                }
            } catch (t: Throwable) {
                null to "the list file could not be read: ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                file.delete()
            }
        }
        val names = reply.getStringArray(K_NAMES) ?: return null to "the reply carried no names"
        val uris = reply.getParcelableArrayList<Uri>(K_URIS) ?: return null to "the reply carried no URIs"
        val sizes = reply.getLongArray(K_SIZES) ?: return null to "the reply carried no sizes"
        return Listing(names.toList(), uris, sizes.toList()) to null
    }

    fun readListing(reply: Bundle): Listing? = readListingWithReason(reply).first

    /**
     * The folder the copier writes its list replies into (G16 §5.2, M7): `noBackupFilesDir`, not `cacheDir`, because the call-start
     * `allocateBytes` may clear caches while the copier is writing a listing the main process reads in the same run. Both processes
     * run as the app's uid, so both reach it; each reply file is still deleted by its reader, and leftovers by [sweepStaleListFiles].
     */
    fun listDir(context: Context): File = File(context.applicationContext.noBackupFilesDir, LIST_DIR)

    /**
     * The folder earlier versions used, under `cacheDir`: its stale leftovers are removed, and the folder once empty, once per process.
     * Returns whether this call did the sweep. Never throws.
     */
    fun sweepOldListDirOnce(context: Context): Boolean {
        if (!oldListSwept.compareAndSet(false, true)) return false
        runCatching {
            val old = File(context.applicationContext.cacheDir, LIST_DIR)
            if (old.isDirectory) {
                sweepStaleListFiles(old)
                if (old.list().isNullOrEmpty()) old.delete()
            }
        }
        return true
    }

    /**
     * Why the copier cannot write [listDir], or null when it can (round 2): the copier must run as the app's uid (the `:drive`
     * process is not isolated) and the folder must be a writable directory. Checked before every list reply; a problem is a failed
     * listing with this reason, never a reply pointing at a file that is not there.
     */
    fun listDirProblem(context: Context, myUid: Int = android.os.Process.myUid()): String? = runCatching {
        val app = context.applicationContext
        if (myUid != app.applicationInfo.uid) return@runCatching "the list folder is not ours: the copier runs as another uid"
        val dir = listDir(app)
        dir.mkdirs()
        when {
            !dir.isDirectory -> "the list folder could not be made in noBackupFilesDir"
            !dir.canWrite() -> "the list folder in noBackupFilesDir is not writable"
            else -> null
        }
    }.getOrElse { "the list folder could not be checked: ${it.javaClass.simpleName}" }

    private val oldListSwept = java.util.concurrent.atomic.AtomicBoolean(false)

    @androidx.annotation.VisibleForTesting
    internal fun resetOldListSweepForTest() = oldListSwept.set(false)

    private const val LIST_DIR = "drive-list"

    /** Leftover list files (a reader that died before deleting one) older than an hour are removed. */
    fun sweepStaleListFiles(dir: File, now: Long = System.currentTimeMillis()) {
        dir.listFiles()?.forEach {
            if (it.name.startsWith(LIST_FILE_PREFIX) && now - it.lastModified() > 60 * 60_000L) it.delete()
        }
    }

    /** What the app already knows about the destination, so the copier never lists the folder again. */
    class Request(
        val src: Uri,
        val folder: Uri,
        val name: String,
        val mime: String,
        val sourceSize: Long,
        val existing: Uri?,
        val existingSize: Long,
        val staging: Uri?,
        /** True when the caller has NOT listed the folder: the copier then looks the name up itself. */
        val lookup: Boolean = false,
    )

    fun copyRequest(r: Request) = Bundle().apply {
        putBoolean(K_LOOKUP, r.lookup)
        putParcelable(K_SRC, r.src)
        putParcelable(K_FOLDER, r.folder)
        putString(K_NAME, r.name)
        putString(K_MIME, r.mime)
        putLong(K_SIZE, r.sourceSize)
        r.existing?.let { putParcelable(K_EXISTING, it) }
        putLong(K_EXISTING_SIZE, r.existingSize)
        r.staging?.let { putParcelable(K_STAGING, it) }
    }

    @Suppress("DEPRECATION")
    fun readCopyRequest(b: Bundle): Request? = Request(
        src = b.getParcelable(K_SRC) ?: return null,
        folder = b.getParcelable(K_FOLDER) ?: return null,
        name = b.getString(K_NAME) ?: return null,
        mime = b.getString(K_MIME) ?: return null,
        sourceSize = b.getLong(K_SIZE),
        existing = b.getParcelable(K_EXISTING),
        existingSize = b.getLong(K_EXISTING_SIZE, -1L),
        staging = b.getParcelable(K_STAGING),
        lookup = b.getBoolean(K_LOOKUP),
    )

    /** The reason a reply gave for failing, or null when it did not fail (or gave none). */
    fun readError(reply: Bundle): String? = if (reply.getBoolean(K_OK)) null else reply.getString(K_ERROR)

    /** What the provider reports for the document a copy ended in, or -1: see [copyReply]. */
    const val K_DRIVE_SIZE = "driveSize"

    /**
     * [driveSize] is the Drive document's length as the provider reports it AFTER the copy (-1 when it will
     * not say). It is what the app checks before deleting the device copy: a delete never rests on "the copy
     * call returned". [name] is the recording the request named, so the app can refuse a reply for another one.
     */
    fun copyReply(result: SafHelper.CopyResult, timings: CopyTimings, driveSize: Long, name: String, driveMtime: Long = -1L) = Bundle().apply {
        putBoolean(K_OK, true)
        putLong(K_DRIVE_SIZE, driveSize)
        putLong(K_DRIVE_MTIME, driveMtime)
        putString(K_NAME, name)
        when (result) {
            is SafHelper.CopyResult.Copied -> {
                putInt(K_KIND, KIND_COPIED); putParcelable(K_RESULT_URI, result.uri); putLong(K_BYTES, result.bytes)
            }
            is SafHelper.CopyResult.AlreadyPresent -> {
                putInt(K_KIND, KIND_ALREADY); putParcelable(K_RESULT_URI, result.uri)
            }
            is SafHelper.CopyResult.Failed -> {
                putInt(K_KIND, KIND_FAILED); putString(K_ERROR, result.reason)
            }
        }
        val map = timings.asMap()
        putStringArray(K_TIMING_NAMES, map.keys.toTypedArray())
        putLongArray(K_TIMING_MS, map.values.toLongArray())
    }

    /**
     * The copier's step timings as one always-on fragment, `lookup=12ms create=930ms`: each step name from the fixed set the copier
     * uses (a name outside it reads `<step>`), each time through [Arg.ms]. Empty when nothing was timed.
     */
    internal fun stepsLine(names: Array<String>, ms: LongArray): SafeLine = SafeLine.of(
        DriveLines.ARG_ONLY,
        Arg.list(
            names.indices.map { i ->
                Arg.line(SafeLine.of(StepWords.templateFor(names[i]), Arg.ms(ms.getOrElse(i) { 0 })))
            },
            ListSep.SPACE,
        ),
    )

    /** A copy reply read back: the result, the copier's step timings, and the Drive document's reported length. */
    data class CopyReply(val result: SafHelper.CopyResult, val steps: SafeLine, val driveSize: Long, val driveMtime: Long = -1L)

    /** Round 4b: the fresh copy's lastModified, read from the provider after the stream was closed; -1 unknown. */
    const val K_DRIVE_MTIME = "driveMtime"

    /**
     * The reply turned back into a result. A successful reply that names another recording than [expectedName]
     * reads as a failure with no Drive length, so nothing is deleted or stamped on it (review C15).
     */
    @Suppress("DEPRECATION")
    fun readCopyReply(reply: Bundle, expectedName: String): CopyReply {
        val names = reply.getStringArray(K_TIMING_NAMES) ?: emptyArray()
        val ms = reply.getLongArray(K_TIMING_MS) ?: LongArray(0)
        val timing = stepsLine(names, ms)
        val driveSize = reply.getLong(K_DRIVE_SIZE, -1L)
        if (!reply.getBoolean(K_OK)) {
            return CopyReply(SafHelper.CopyResult.Failed(reply.getString(K_ERROR) ?: "the copier gave no reason"), timing, -1L)
        }
        val repliedFor = reply.getString(K_NAME)
        if (repliedFor != expectedName) {
            return CopyReply(
                SafHelper.CopyResult.Failed("the copier's reply was for ${repliedFor?.let(CallEndLog::safeName) ?: "no name"}, not ${CallEndLog.safeName(expectedName)}; ignored"), timing, -1L,
            )
        }
        val uri = reply.getParcelable<Uri>(K_RESULT_URI)
        val result = when (reply.getInt(K_KIND)) {
            KIND_COPIED -> if (uri != null) SafHelper.CopyResult.Copied(uri, reply.getLong(K_BYTES))
            else SafHelper.CopyResult.Failed("the copier returned no document")
            KIND_ALREADY -> if (uri != null) SafHelper.CopyResult.AlreadyPresent(uri)
            else SafHelper.CopyResult.Failed("the copier returned no document")
            else -> SafHelper.CopyResult.Failed(reply.getString(K_ERROR) ?: "copy failed")
        }
        return CopyReply(result, timing, driveSize, reply.getLong(K_DRIVE_MTIME, -1L))
    }
}

/**
 * The on-disk form of a folder listing ([DriveCopyProtocol.listReplyViaFile]): a count, then per entry the
 * name, the document URI and the length. Plain strings and numbers, so it needs nothing from Android.
 */
object ListingCodec {
    fun write(names: List<String>, uris: List<String>, sizes: List<Long>, out: OutputStream) {
        require(names.size == uris.size && names.size == sizes.size) { "listing columns differ in length" }
        val data = DataOutputStream(out)
        data.writeInt(names.size)
        for (i in names.indices) {
            data.writeUTF(names[i])
            data.writeUTF(uris[i])
            data.writeLong(sizes[i])
        }
        data.flush()
    }

    fun read(input: InputStream): Triple<List<String>, List<String>, List<Long>> {
        val data = DataInputStream(input)
        val count = data.readInt()
        require(count >= 0) { "negative entry count $count" }
        val names = ArrayList<String>(count)
        val uris = ArrayList<String>(count)
        val sizes = ArrayList<Long>(count)
        repeat(count) {
            names += data.readUTF()
            uris += data.readUTF()
            sizes += data.readLong()
        }
        return Triple(names, uris, sizes)
    }
}
