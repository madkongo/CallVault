/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.baba.callvault.data.recordings.db.MergePartEntry
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.*
import com.baba.callvault.system.updates.UpdateCallGate
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.io.*
import java.security.MessageDigest

/** The preparation worker owns only descriptors and fresh files. It has no publication callback. */
internal object MergeIO {
    internal var limitForTest: Long? = null
    internal var close: (ParcelFileDescriptor) -> Unit = { it.close() }
    internal var stream: (Context, Uri) -> InputStream? = { c, uri -> c.contentResolver.openInputStream(uri) }
    internal var query: (Context, Uri) -> StagedPublish.Doc? = { c, uri ->
        if (uri.scheme == "file") File(requireNotNull(uri.path)).let { StagedPublish.Doc(it.name,null,it.length()) }
        else SafPublish.queryDoc(c,uri.toString())
    }

    class Refusal(val why: MergeFailure) : Exception()
    fun checkCall(context: Context) {
        if (!UpdateCallGate.callFree(context, "creating recordings")) throw Refusal(MergeFailure.CALL_ACTIVE)
    }

    data class Source(val digest: ByteArray?, val download: File?)
    data class Prepared(val files: List<File>, val manifest: List<MergePartEntry>,
                        val boundaries: List<AudioConcat.PartBoundary> = emptyList(),
                        val inputs: List<Source> = emptyList())

    fun prepare(context: Context, held: RunClaim.Held, split: Boolean, dir: File): Prepared {
        val sizes = held.sources.map { if (it.localUri == null) it.driveSizeBytes else it.localSizeBytes }
        val cap = if (sizes.any { it == null || it <= 0 }) 900_000L
            else SafPublish.writeCapMs(sizes.fold(0L) { sum, n -> Math.addExact(sum, requireNotNull(n)) })
        val result = BoundedCall.run(BoundedName.MERGE_PREPARE, limitForTest ?: cap, { CallEndLog.record(context,it) }) {
            val opened = arrayListOf<ParcelFileDescriptor>()
            val readers = arrayListOf<FileInputStream>()
            try {
                val inputs = held.sources.map { row ->
                    checkCall(context)
                    val download = if (row.localUri == null) {
                        if (split) throw Refusal(MergeFailure.MERGED_NOT_ON_PHONE)
                        val remote = Uri.parse(requireNotNull(row.driveUri))
                        val temp = File.createTempFile("download-", ".tmp", dir)
                        requireNotNull(stream(context,remote)).use { input -> temp.outputStream().use { copy(context,input,it) } }
                        check(temp.length() > 0 && (row.driveSizeBytes == null || row.driveSizeBytes == temp.length()))
                        temp
                    } else null
                    val uri = download?.let { Uri.fromFile(it) } ?: Uri.parse(requireNotNull(row.localUri))
                    checkCall(context)
                    val fd = requireNotNull(context.contentResolver.openFileDescriptor(uri,"r")).also { opened.add(it) }
                    val reader = FileInputStream(fd.fileDescriptor).also { readers.add(it) }
                    Source(sourceDigest(context,reader),download)
                }
                val sources = opened.map { it.fileDescriptor }
                val counts = sources.mapIndexed { i, fd ->
                    checkCall(context)
                    val count = MergeFormat.frameCount(fd)
                    if (count <= 0) MergeManifest.incomplete()
                    if (held.parts[i].isNotEmpty()) MergeManifest.partition(held.parts[i],count)
                    count
                }
                checkCall(context)
                val staged = if (split) cutParts(context,held,dir,sources.single()) else join(context,held,dir,sources,counts)
                staged.copy(inputs=inputs)
            } finally {
                try { closeAll(readers) { it.close() } } finally { closeAll(opened,close) }
            }
        }
        return when (result) {
            is BoundedResult.Done -> result.value
            is BoundedResult.Threw -> throw result.error
            BoundedResult.Busy -> throw Refusal(MergeFailure.BUSY)
            else -> throw IOException("source unavailable")
        }
    }

    // Borrow the exact descriptor passed to the codec. Positional reads leave its cursor
    // alone. The preparation worker owns and closes all descriptors in its finally.
    private fun sourceDigest(c: Context, reader: FileInputStream): ByteArray? {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = java.nio.ByteBuffer.allocate(64 * 1024)
        val channel = reader.channel
        var offset = 0L
        try {
            while (true) {
                checkCall(c)
                buffer.clear()
                val n = channel.read(buffer,offset)
                if (n < 0) return hash.digest().takeIf { offset > 0 }
                if (n == 0) throw IOException("no source progress")
                hash.update(buffer.array(),0,n)
                offset = Math.addExact(offset,n.toLong())
            }
        } catch (e: IOException) {
            CallEndLog.record(c,SafeLine.of(UnMergeLines.THREW,Arg.count(6),Arg.cls(e)))
            // A non-seekable source cannot authorize a shortcut or duplicate cleanup.
            return null
        }
    }

    fun duplicate(c: Context, file: File, remote: Uri, digest: ByteArray): Boolean {
        val size = file.length()
        if (size <= 0) return false
        val proof = DocumentProbe.bounded(c,remote.authority.orEmpty(),limitForTest ?: SafPublish.writeCapMs(size)) {
            checkCall(c)
            file.inputStream().use { src -> requireNotNull(stream(c,remote)).use { compare(c,src,it) } }
        }
        return proof is DocumentProbe.Bounded.Value && digest.contentEquals(proof.value)
    }

    private fun <T> closeAll(opened: List<T>, closeOne: (T) -> Unit) {
        var failure: Exception? = null
        for (item in opened) try { closeOne(item) } catch (e: Exception) { failure = e }
        failure?.let { throw it }
    }

    private fun cutParts(c: Context, held: RunClaim.Held, dir: File, source: FileDescriptor): Prepared {
        val parts = held.parts.single()
        val files = parts.map { File.createTempFile("cut-", ".tmp",dir) }
        val opened = arrayListOf<RandomAccessFile>()
        try {
            val cuts = parts.map { AudioSplit.Cut(it.frameStart,it.frameCount,it.encoderDelayUs,it.encoderPaddingUs) }
            val fds = files.map { RandomAccessFile(it,"rw").also { out -> opened.add(out) }.fd }
            AudioSplit.split(source,cuts,fds) { checkCall(c) }
        } finally { closeAll(opened) { it.close() } }
        files.forEachIndexed { i, file ->
            checkCall(c)
            if (FileInputStream(file).use { MergeFormat.frameCount(it.fd) } != parts[i].frameCount) MergeManifest.incomplete()
        }
        return Prepared(files,parts)
    }

    private fun join(c: Context, held: RunClaim.Held, dir: File, sources: List<FileDescriptor>, counts: List<Int>): Prepared {
        val file = File.createTempFile("join-", ".tmp",dir)
        val boundaries = RandomAccessFile(file,"rw").use { out -> AudioConcat.concat(sources,out.fd) { checkCall(c) } }
        if (boundaries.size != counts.size) MergeManifest.incomplete()
        var end = 0L
        val inputs = held.sources.mapIndexed { i, row ->
            val boundary = boundaries[i]
            if (boundary.frameStart.toLong() != end || boundary.frameCount != counts[i]) MergeManifest.incomplete()
            end = Math.addExact(end,counts[i].toLong())
            Math.toIntExact(end)
            MergeManifest.Input(row.displayName,row.lastModified,held.parts[i],row.origin.name)
        }
        val parts = MergeManifest.flatten(inputs,boundaries).map { it.copy(mergedName=held.key) }
        checkCall(c)
        MergeManifest.partition(parts,FileInputStream(file).use { MergeFormat.frameCount(it.fd) })
        return Prepared(listOf(file),parts,boundaries)
    }

    fun copy(context: Context, input: InputStream, out: OutputStream): Long {
        val buf = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            checkCall(context)
            val n = input.read(buf)
            if (n < 0) return count
            check(n > 0)
            out.write(buf,0,n)
            count = Math.addExact(count,n.toLong())
        }
    }

    fun compare(c: Context, src: InputStream, dest: InputStream): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        val other = ByteArray(buf.size)
        val reader = DataInputStream(dest)
        while (true) {
            checkCall(c)
            val n = src.read(buf)
            if (n < 0) break
            check(n > 0)
            reader.readFully(other,0,n)
            for (i in 0 until n) check(buf[i] == other[i])
            hash.update(buf,0,n)
        }
        checkCall(c)
        check(reader.read() == -1)
        return hash.digest()
    }

    fun confirm(c: Context, file: File, uri: Uri, name: String): Pair<Long, ByteArray> {
        val length = file.length()
        check(length > 0)
        checkCall(c)
        val meta = DocumentProbe.bounded(c,uri.authority.orEmpty(),limitForTest ?: 4000L) { query(c,uri) }
        val doc = (meta as? DocumentProbe.Bounded.Value)?.value
        check(doc?.name == name && doc.size == length)
        checkCall(c)
        val proof = DocumentProbe.bounded(c,uri.authority.orEmpty(),SafPublish.writeCapMs(length)) {
            file.inputStream().use { src -> requireNotNull(stream(c,uri)).use { compare(c,src,it) } }
        }
        check(proof is DocumentProbe.Bounded.Value)
        return length to proof.value
    }
}
