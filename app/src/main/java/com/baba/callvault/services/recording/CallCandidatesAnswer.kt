/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The recorder's `voipCallCandidates` answer, read back in the app (G03-A, BabApps #433 §2.2).
 *
 * Every source keeps its own state. UNREAD (failed, timed out, anonymised, garbled, an old recorder) is never read as
 * EMPTY: a rule that needs "this app is not there" needs EMPTY. NOT_READ is a source the recorder had no reason to read
 * (no skip was possible), which says nothing either way.
 */
internal object CallCandidatesAnswer {

    enum class State { READ, EMPTY, UNREAD, NOT_READ }

    /** One live capture: [source] is the recorder's short name (`VC`, `MIC`, ...). */
    data class Cap(val uid: Int, val source: String, val silenced: Boolean?) {
        val isVoiceComm: Boolean get() = source == VC
    }

    data class Parsed(
        /** The reply was null, empty or not `v1;`: an old recorder, a timeout or a throw. Every source is UNREAD. */
        val unknown: Boolean,
        val capState: State,
        val caps: List<Cap>,
        val playState: State,
        val players: List<Int>,
        val modeState: State,
        val modeUid: Int?,
        val telState: State,
        val telPackages: List<String>,
        /** The recorder saw a Telecom call line in a shape it does not know (logged once, L3). */
        val telFormatMismatch: Boolean,
        val filtered: Int,
        val recorderMs: Long?,
        /** The host could not read Telecom's cheap "is a call up" gate and read the full dump instead (BabApps #579 round 4, D1). */
        val telGateUnread: Boolean = false,
        /** The `voipJudgeRead` fields (BabApps #579 D23): ABSENT = the recorder does not send it (an old host), UNREAD = it sent a word it could not read. */
        val judge: JudgeFields = JudgeFields.UNREAD,
    )

    /** A field's state: ABSENT (not sent: an old host), READ (a value), EMPTY (`-`: none), UNREAD (`unread` or a word this app does not know). */
    enum class Seen { ABSENT, READ, EMPTY, UNREAD }

    enum class Gate { ABSENT, NONE, IN, UNREAD }

    /** `tmanaged`: NOT_READ = `-` (the host reads it only with the gate in). */
    enum class Managed { ABSENT, NO, YES, NOT_READ, UNREAD }

    enum class RecSource { ABSENT, PUSH, POLL, UNREAD }

    data class Pkgs(val seen: Seen, val pkgs: List<String> = emptyList())

    data class Holder(val uid: Int, val pkg: String)

    data class Holders(val seen: Seen, val holders: List<Holder> = emptyList())

    /** [deaths] null = the host has no audioserver linked (`unlinked`). Only meaningful when [seen] is READ. */
    data class Epoch(val seen: Seen, val nonce: String = "", val deaths: Long? = null)

    /** The judge read's own fields; [UNREAD] for a reply that is not a `v1;` answer at all. */
    data class JudgeFields(
        val gate: Gate,
        val ongoing: Pkgs,
        val self: Pkgs,
        val managed: Managed,
        val rec: Holders,
        val recSource: RecSource,
        val epoch: Epoch,
    ) {
        companion object {
            val UNREAD = JudgeFields(Gate.UNREAD, Pkgs(Seen.UNREAD), Pkgs(Seen.UNREAD), Managed.UNREAD, Holders(Seen.UNREAD), RecSource.UNREAD, Epoch(Seen.UNREAD))
        }
    }

    const val VC = "VC"

    val UNKNOWN = Parsed(
        unknown = true, capState = State.UNREAD, caps = emptyList(), playState = State.UNREAD, players = emptyList(),
        modeState = State.UNREAD, modeUid = null, telState = State.UNREAD, telPackages = emptyList(),
        telFormatMismatch = false, filtered = 0, recorderMs = null,
    )

    /** Any reply that is not a `v1;` answer (null, empty, an old recorder's empty parcel) is [UNKNOWN]. */
    fun parse(answer: String?): Parsed {
        val text = answer?.trim().orEmpty()
        if (!text.startsWith("v1;")) return UNKNOWN
        val fields = text.removePrefix("v1;").split(';').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
        }.toMap()
        val (capState, caps) = list(fields["cap"]) { item ->
            val bits = item.split(':')
            if (bits.size != 3) null else {
                val uid = bits[0].toIntOrNull()
                val silenced = when (bits[2]) { "true" -> true; "false" -> false; "null" -> null; else -> return@list null }
                if (uid == null || bits[1].isBlank()) null else Cap(uid, bits[1], silenced)
            }
        }
        val (playState, players) = list(fields["play"]) { it.toIntOrNull() }
        val modeRaw = fields["mode"]
        val (modeState, modeUid) = when (modeRaw) {
            "empty" -> State.EMPTY to null
            "not-read" -> State.NOT_READ to null
            null, "unread" -> State.UNREAD to null
            else -> modeRaw.toIntOrNull()?.let { State.READ to it } ?: (State.UNREAD to null)
        }
        val telRaw = fields["tel"]
        val telMismatch = telRaw == "unread:format"
        val (telState, telPackages) = when {
            telRaw == null || telRaw.startsWith("unread") -> State.UNREAD to emptyList()
            telRaw == "empty" -> State.EMPTY to emptyList()
            telRaw == "not-read" -> State.NOT_READ to emptyList()
            else -> telRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .takeIf { it.isNotEmpty() }?.let { State.READ to it } ?: (State.UNREAD to emptyList())
        }
        return Parsed(
            unknown = false, capState = capState, caps = caps, playState = playState, players = players,
            modeState = modeState, modeUid = modeUid, telState = telState, telPackages = telPackages,
            telFormatMismatch = telMismatch, filtered = fields["filtered"]?.toIntOrNull() ?: 0, recorderMs = fields["ms"]?.toLongOrNull(),
            telGateUnread = fields["tgate"] == "unread",
            judge = CallCandidatesJudgeFields.parse(fields),
        )
    }

    /** `empty`, `unread` or a comma list; one item that does not parse makes the whole source UNREAD (never a shorter list). */
    private fun <T> list(raw: String?, item: (String) -> T?): Pair<State, List<T>> = when (raw) {
        null, "unread" -> State.UNREAD to emptyList()
        "empty" -> State.EMPTY to emptyList()
        else -> {
            val parsed = raw.split(',').map { item(it.trim()) }
            if (parsed.any { it == null } || parsed.isEmpty()) State.UNREAD to emptyList()
            else State.READ to parsed.filterNotNull()
        }
    }
}
