/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

/**
 * `callWatchSession()`'s answer (design §5.7 step 1): `v1;sessions=<id>:<state>,...`. Only the recorder's own watch sessions, never a
 * number. A live session is RECORDING or ENDING (its call's IDLE was seen); an ENDED one waits for adoption.
 */
object CallWatchSessions {
    enum class State { RECORDING, ENDING, ENDED }

    data class Session(val id: String, val state: State) {
        val isLive: Boolean get() = state != State.ENDED
    }

    fun encode(sessions: List<Session>): String = "v1;sessions=" + sessions.joinToString(",") { "${it.id}:${it.state.name}" }

    /** Null for anything unreadable (another version, a malformed entry); an empty list when there are none. */
    fun parse(text: String?): List<Session>? {
        if (text == null || !text.startsWith("v1;sessions=")) return null
        val body = text.removePrefix("v1;sessions=")
        if (body.isEmpty()) return emptyList()
        return runCatching {
            body.split(',').map { e ->
                val (id, state) = e.split(':').also { require(it.size == 2 && ID.matches(it[0])) }
                Session(id, State.valueOf(state))
            }
        }.getOrNull()
    }

    /** The one live session, if any (the recorder runs at most one: one latch). */
    fun live(text: String?): Session? = parse(text)?.firstOrNull { it.isLive }

    private val ID = Regex("[0-9a-f]{1,16}")
}
