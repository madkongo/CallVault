/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.services.recording.callswitch.SwitchThresholds

/**
 * The CLIENT UIDS of the live voice-communication playback tracks (G02-D3 design §2.3): who is playing call audio into the loopback sink right now. A read that
 * fails or does not answer in time is NULL, never an empty list: the sink's privacy rule treats "unknown" as a foreign player.
 *
 * Same hidden-API read as [VcPlayerIds] (the shell holds `MODIFY_AUDIO_ROUTING`), but the uid is what is wanted here.
 */
internal object VcPlayerUids {
    /** One playback configuration, as far as the sink's privacy rule cares. */
    data class Player(val uid: Int, val voiceCall: Boolean, val active: Boolean)

    /** The uids of the active call-voice players among [players]. A track that is registered but not playing puts no audio into the sink. */
    fun pick(players: List<Player>): List<Int> = players.filter { it.voiceCall && it.active }.map { it.uid }.distinct().sorted()

    private const val USAGE_VOICE_COMMUNICATION = 2

    /** The uids, read now on the calling thread (blocking binder call); null when anything about the read fails. */
    fun read(): List<Int>? = runCatching {
        val list = VcPlayerIds.activeConfigurations() ?: return null
        pick(list.filterNotNull().map { c ->
            val attrs = c.javaClass.getMethod("getAudioAttributes").invoke(c)
            val usage = attrs?.javaClass?.getMethod("getUsage")?.invoke(attrs) as? Int
            val active = runCatching { c.javaClass.getMethod("isActive").invoke(c) as? Boolean }.getOrNull() ?: true
            val uid = c.javaClass.getMethod("getClientUid").invoke(c) as? Int ?: throw IllegalStateException("no client uid")
            Player(uid, usage == USAGE_VOICE_COMMUNICATION, active)
        })
    }.getOrNull()

    /** [read] with a bound of [SwitchThresholds.PLAYER_READ_BOUND_MS]: a timeout, a busy slot (an earlier read still hangs) or a throw is null (UNKNOWN). */
    fun readBounded(): List<Int>? =
        (BoundedCall.run(BoundedName.SINK_PLAYERS, SwitchThresholds.PLAYER_READ_BOUND_MS) { read() } as? BoundedResult.Done)?.value
}
