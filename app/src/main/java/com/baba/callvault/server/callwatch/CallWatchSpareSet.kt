/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * The spares the app armed (design 2026-12-10 §5.6): per spare an audio, a journal and a facts fd, named by the id the app wrote into the
 * facts file. A spare is ARMED, LIVE (a session records into it) or ENDED (waiting for adoption). Re-arming replaces only ARMED spares; a
 * LIVE or ENDED one is kept until the app adopts it. The facts file is rewritten whole at start, IDLE and end, so it survives a recorder death.
 */
class CallWatchSpareSet(private val log: CallWatchLog) {
    enum class State { ARMED, TAKEN, LIVE, ENDED }

    class Spare(val id: String, val audio: ParcelFileDescriptor, val journal: ParcelFileDescriptor, val facts: ParcelFileDescriptor) {
        var state = State.ARMED
        /** adoptSession handed this ENDED spare to the app at least once; only then can the app's confirm release it (review H6). */
        var handed = false
        val known = linkedMapOf<String, String>()
        fun close() = listOf(audio, journal, facts).forEach { runCatching { it.close() } }
    }

    private val all = LinkedHashMap<String, Spare>()

    /** Replaces every ARMED spare with the new set; answers how many are armed now. An fd group without a readable id is closed. */
    @Synchronized
    fun replaceUnused(fds: Array<out ParcelFileDescriptor>): Int {
        all.values.filter { it.state == State.ARMED }.forEach { it.close(); all.remove(it.id) }
        fds.toList().chunked(FDS).forEach { g ->
            val id = if (g.size == FDS) readId(g[2]) else null
            if (id == null || all.containsKey(id)) {
                g.forEach { runCatching { it.close() } }
                if (id == null) log.add("CW_ARM spare_unreadable")
            } else {
                all[id] = Spare(id, g[0], g[1], g[2]).also { it.known["id"] = id }
            }
        }
        return all.values.count { it.state == State.ARMED }
    }

    @Synchronized fun nextId(): String? = all.values.firstOrNull { it.state == State.ARMED }?.id

    @Synchronized fun take(id: String): Spare? = all[id]?.takeIf { it.state == State.ARMED }?.also { it.state = State.TAKEN }

    @Synchronized fun giveBack(s: Spare) { if (s.state == State.TAKEN) s.state = State.ARMED }

    @Synchronized fun markLive(s: Spare) { s.state = State.LIVE }

    @Synchronized fun markEnded(id: String) { all[id]?.state = State.ENDED }

    @Synchronized
    fun writeFacts(id: String, facts: Map<String, String>) {
        val s = all[id] ?: return
        s.known.putAll(facts)
        s.known["host_pid"] = android.os.Process.myPid().toString()
        val text = "v=1;" + s.known.entries.joinToString(";") { "${it.key}=${it.value}" } + "\n"
        runCatching {
            // Through an owned dup closed here (OP12 2026-12-10: CloseGuard flagged a channel on the spare's own fd at every call end).
            android.os.ParcelFileDescriptor.dup(s.facts.fileDescriptor).use { dup ->
                FileOutputStream(dup.fileDescriptor).channel.use { ch ->
                    ch.truncate(0)
                    ch.write(ByteBuffer.wrap(text.toByteArray()), 0)
                    ch.force(false)
                }
            }
        }.onFailure { log.add("CW_FACTS write_failed=${it.javaClass.simpleName}") }
    }

    /**
     * §5.7 step 5: ENDED only. The bundle carries the facts line and dups of the three fds. The recorder KEEPS the spare (review H6): the
     * app may die, or fail to judge or publish, after this; only its confirm ([release]) lets the recorder forget it. A repeat hands it again.
     */
    @Synchronized
    fun adopt(id: String?, live: String?, discarded: Boolean): Bundle = Bundle().apply {
        val s = id?.let { all[it] }
        when {
            id != null && id == live -> { putString(CallWatchWire.KEY_REFUSED, "live"); log.add("CW_ADOPT refused=live") }
            s == null || s.state != State.ENDED -> { putString(CallWatchWire.KEY_REFUSED, "unknown"); log.add("CW_ADOPT refused=unknown") }
            else -> {
                putString(CallWatchWire.KEY_FACTS, "v=1;" + s.known.entries.joinToString(";") { "${it.key}=${it.value}" } + if (discarded) ";discard=1" else "")
                val dups = mutableListOf<ParcelFileDescriptor>()
                val again = s.handed
                try {
                    listOf(CallWatchWire.KEY_AUDIO to s.audio, CallWatchWire.KEY_JOURNAL to s.journal, CallWatchWire.KEY_FACTS_FD to s.facts).forEach { (k, fd) ->
                        val d = fd.dup().also { dups += it }
                        putParcelable(k, d)
                    }
                    s.handed = true
                    log.add("CW_ADOPT handed=1 again=${if (again) 1 else 0} decision=${s.known["decision"] ?: "none"}")
                } catch (e: Exception) {
                    dups.forEach { runCatching { it.close() } }
                    listOf(CallWatchWire.KEY_AUDIO, CallWatchWire.KEY_JOURNAL, CallWatchWire.KEY_FACTS_FD).forEach { remove(it) }
                    putString(CallWatchWire.KEY_REFUSED, "dup_failed")
                    log.add("CW_ADOPT refused=dup_failed err=${e.javaClass.simpleName}")
                }
            }
        }
    }

    /** The app confirmed it took the ENDED spare [id] it was handed (review H6): only now the recorder closes and forgets it. */
    @Synchronized
    fun release(id: String): Boolean {
        val s = all[id]?.takeIf { it.state == State.ENDED && it.handed } ?: return false
        s.close()
        all.remove(id)
        return true
    }

    /**
     * The worker could not start the capture of [id] (review H4): its file is emptied and it is ARMED again for the next call; nothing of
     * it is ever adopted (it holds no call audio). A truncate that fails keeps it out of use (closed and forgotten; the app re-arms).
     */
    @Synchronized
    fun revertFailed(id: String) {
        val s = all[id]?.takeIf { it.state == State.LIVE || it.state == State.ENDED } ?: return
        val emptied = runCatching { FileOutputStream(s.audio.fileDescriptor).channel.truncate(0) }.isSuccess
        if (!emptied) {
            log.add("CW_START revert=failed")
            s.close()
            all.remove(id)
            return
        }
        if (!resetJournal(s)) log.add("CW_START revert_journal=failed")
        s.known.keys.retainAll(setOf("id"))
        s.state = State.ARMED
        s.handed = false
        writeFacts(id, emptyMap())
    }

    /**
     * Fix round 2 N2: the spare's AAC journal back to the app's preamble, so records of an earlier failed start never precede this capture's
     * (a rescued journal must describe only its own audio). False when it could not be done (the capture still runs; the caller logs it).
     */
    @Synchronized
    fun resetJournal(s: Spare): Boolean = runCatching {
        android.os.ParcelFileDescriptor.dup(s.journal.fileDescriptor).use { dup ->
            FileOutputStream(dup.fileDescriptor).channel.use { ch -> if (ch.size() > JOURNAL_PREAMBLE) ch.truncate(JOURNAL_PREAMBLE) }
        }
    }.isSuccess

    @Synchronized fun listWire(): String = "v1;ids=" + all.values.joinToString(",") { "${it.id}:${it.state.name}" }

    /**
     * The id the app wrote at the head of the facts file (`v=1;id=<hex>`), read without moving the fd's offset. Read through an owned dup
     * that is closed here: a channel opened on the spare's own fd and left to the GC could close that fd under the capture (emulator
     * journey 2026-12-10: CloseGuard flagged it at every arm).
     */
    private fun readId(facts: ParcelFileDescriptor): String? = runCatching {
        val buf = ByteBuffer.allocate(MAX_HEAD)
        ParcelFileDescriptor.AutoCloseInputStream(facts.dup()).use { it.channel.read(buf, 0) }
        val head = String(buf.array(), 0, buf.position())
        Regex("""(?:^|;)id=([0-9a-f]{1,16})(?:;|\n|$)""").find(head)?.groupValues?.get(1)
    }.getOrNull()

    companion object {
        const val FDS = 3
        private const val MAX_HEAD = 512
        private val JOURNAL_PREAMBLE = com.baba.callvault.media.journal.AacJournal.PREAMBLE_BYTES.toLong()
    }
}
