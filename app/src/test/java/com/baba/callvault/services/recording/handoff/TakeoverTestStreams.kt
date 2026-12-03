package com.baba.callvault.services.recording.handoff

import com.baba.callvault.server.TakeoverCtl
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue

/** An input a test feeds from another thread: blocking reads, `available()` of what is queued, EOF on [eof] or close (as a pipe). */
class BlockingBytes : InputStream() {
    private val q = LinkedBlockingQueue<ByteArray>()
    private var cur = ByteArray(0)
    private var pos = 0
    @Volatile private var closed = false
    private val eofMark = ByteArray(0)

    fun push(b: ByteArray) { q.put(b) }
    fun push(e: TakeoverCtl.Event) = push(TakeoverCtl.encode(e))
    fun eof() { q.put(eofMark) }

    private fun fill(block: Boolean): Boolean {
        while (pos >= cur.size) {
            if (closed) return false
            val next = (if (block) q.take() else q.poll()) ?: return false
            if (next === eofMark) { closed = true; return false }
            cur = next; pos = 0
        }
        return true
    }

    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (!fill(true)) return -1
        val n = minOf(len, cur.size - pos)
        System.arraycopy(cur, pos, b, off, n); pos += n
        return n
    }

    override fun available(): Int {
        if (closed) return 0
        fill(false)
        return (cur.size - pos) + q.sumOf { it.size }
    }

    override fun close() { closed = true; q.put(eofMark) }
}

/** A sink that records every byte and can be made to fail. */
class RecordingSink : OutputStream() {
    val bytes = ByteArrayOutputStream()
    @Volatile var failWith: java.io.IOException? = null
    @Volatile var closed = false
    override fun write(b: Int) { failWith?.let { throw it }; synchronized(bytes) { bytes.write(b) } }
    override fun write(b: ByteArray, off: Int, len: Int) { failWith?.let { throw it }; synchronized(bytes) { bytes.write(b, off, len) } }
    override fun close() { closed = true }
    fun snapshot(): ByteArray = synchronized(bytes) { bytes.toByteArray() }
}

/** Mono PCM-16 of [frames] frames, a counting pattern (so a dropped or reordered byte shows) at a sound level. */
fun patternMono(frames: Int, from: Int = 0): ByteArray {
    val out = ByteArray(frames * 2)
    for (i in 0 until frames) {
        val s = 3_000 + ((from + i) % 500)
        out[2 * i] = s.toByte(); out[2 * i + 1] = (s shr 8).toByte()
    }
    return out
}
