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
import java.io.FileInputStream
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
            FileOutputStream(s.facts.fileDescriptor).channel.let { ch ->
                ch.truncate(0)
                ch.write(ByteBuffer.wrap(text.toByteArray()), 0)
                ch.force(false)
            }
        }.onFailure { log.add("CW_FACTS write_failed=${it.javaClass.simpleName}") }
    }

    /** §5.7 step 5: ENDED only. The bundle carries the facts line and dups of the three fds; the recorder then forgets the spare. */
    @Synchronized
    fun adopt(id: String?, live: String?, discarded: Boolean): Bundle = Bundle().apply {
        val s = id?.let { all[it] }
        when {
            id != null && id == live -> { putString(CallWatchWire.KEY_REFUSED, "live"); log.add("CW_ADOPT refused=live") }
            s == null || s.state != State.ENDED -> putString(CallWatchWire.KEY_REFUSED, "unknown")
            else -> {
                putString(CallWatchWire.KEY_FACTS, "v=1;" + s.known.entries.joinToString(";") { "${it.key}=${it.value}" } + if (discarded) ";discard=1" else "")
                runCatching {
                    putParcelable(CallWatchWire.KEY_AUDIO, s.audio.dup())
                    putParcelable(CallWatchWire.KEY_JOURNAL, s.journal.dup())
                    putParcelable(CallWatchWire.KEY_FACTS_FD, s.facts.dup())
                }.onFailure { putString(CallWatchWire.KEY_REFUSED, "dup_failed") }
                if (!containsKey(CallWatchWire.KEY_REFUSED)) {
                    s.close()
                    all.remove(s.id)
                    log.add("CW_ADOPT handed=1 decision=${s.known["decision"] ?: "none"}")
                }
            }
        }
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
        s.known.keys.retainAll(setOf("id"))
        s.state = State.ARMED
        s.handed = false
        writeFacts(id, emptyMap())
    }

    @Synchronized fun listWire(): String = "v1;ids=" + all.values.joinToString(",") { "${it.id}:${it.state.name}" }

    /** The id the app wrote at the head of the facts file (`v=1;id=<hex>`), read without moving the fd's offset. */
    private fun readId(facts: ParcelFileDescriptor): String? = runCatching {
        val buf = ByteBuffer.allocate(MAX_HEAD)
        FileInputStream(facts.fileDescriptor).channel.read(buf, 0)
        val head = String(buf.array(), 0, buf.position())
        Regex("""(?:^|;)id=([0-9a-f]{1,16})(?:;|\n|$)""").find(head)?.groupValues?.get(1)
    }.getOrNull()

    companion object {
        const val FDS = 3
        private const val MAX_HEAD = 512
    }
}
