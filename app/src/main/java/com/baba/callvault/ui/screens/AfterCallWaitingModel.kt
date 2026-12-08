/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.services.recording.aftercall.AfterCallPolicy

/**
 * The waiting-calls list's own state, kept out of the composable so it can be tested and saved across a rotation (round 2, H2).
 *
 * A Delete tap changes NOTHING in the store: the call is only marked here, its row reads "Deleted · Undo", and its question
 * notification stays. The delete is committed ([due], or when the list closes) after the 10 s Undo window, never before. Undo just
 * drops the mark, so it "restores" the row and the notification because neither was touched.
 *
 * [pending]: call name to the elapsed-clock time of its Delete tap. [batch]: the names one Delete all marked together (for Undo all).
 */
internal data class WaitingListModel(val pending: Map<String, Long> = emptyMap(), val batch: List<String> = emptyList()) {

    fun delete(name: String, nowMs: Long): WaitingListModel = copy(pending = pending + (name to nowMs), batch = batch - name)

    fun deleteAll(names: List<String>, nowMs: Long): WaitingListModel =
        copy(pending = pending + names.associateWith { nowMs }, batch = names.distinct())

    fun undo(name: String): WaitingListModel = copy(pending = pending - name, batch = batch - name)

    fun undoAll(): WaitingListModel = copy(pending = pending - batch.toSet(), batch = emptyList())

    /** Drops marks of calls that left the store by themselves (answered in the shade, deleted elsewhere). */
    fun onlyIn(present: Set<String>): WaitingListModel =
        if (pending.keys.all { it in present }) this else copy(pending = pending.filterKeys { it in present }, batch = batch.filter { it in present })

    /** The names whose Undo window has run out. */
    fun due(nowMs: Long, windowMs: Long = AfterCallPolicy.DELETE_UNDO_WINDOW_MS): List<String> =
        pending.filterValues { nowMs - it >= windowMs }.keys.toList()

    /** How long until the next mark falls due; null when none is waiting. */
    fun nextDueInMs(nowMs: Long, windowMs: Long = AfterCallPolicy.DELETE_UNDO_WINDOW_MS): Long? =
        pending.values.minOrNull()?.let { (it + windowMs - nowMs).coerceAtLeast(0L) }

    /** One line per mark and per batch name, for rememberSaveable. */
    fun encode(): ArrayList<String> = ArrayList(pending.map { (n, at) -> "p|$at|$n" } + batch.map { "b|0|$it" })

    companion object {
        fun decode(lines: List<String>): WaitingListModel {
            val pending = LinkedHashMap<String, Long>()
            val batch = ArrayList<String>()
            for (line in lines) {
                val kind = line.substringBefore('|')
                val rest = line.substringAfter('|', "")
                val at = rest.substringBefore('|').toLongOrNull() ?: continue
                val name = rest.substringAfter('|', "")
                if (name.isEmpty()) continue
                if (kind == "p") pending[name] = at else if (kind == "b") batch += name
            }
            return WaitingListModel(pending, batch)
        }

        /** The list closes by itself when nothing is undecided and no Undo is pending; never a "0 calls" dialog. */
        fun shouldClose(loaded: Boolean, undecidedRows: Int, pendingMarks: Int): Boolean = loaded && undecidedRows == 0 && pendingMarks == 0

        /** A list that opens by itself ignores taps for its first moments, so the tap that opened the app cannot answer a call. */
        const val TAP_GUARD_MS = 600L

        fun acceptsTap(openedAtMs: Long, nowMs: Long): Boolean = nowMs - openedAtMs >= TAP_GUARD_MS
    }
}
