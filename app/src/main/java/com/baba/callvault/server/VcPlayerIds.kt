/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The player interface ids of the call-voice (USAGE_VOICE_COMMUNICATION) playback tracks, read in the recorder by reflection
 * (G03 §5.1). An id is given once per track per boot, so a track created after the arm can never carry an id from the arm's
 * snapshot. Null when anything about the read fails: the caller treats null as unknown, which always starts.
 */
internal object VcPlayerIds {
    /** One playback configuration, as far as LateStartCheck cares. */
    data class Player(val piid: Int, val voiceCall: Boolean, val active: Boolean)

    /** A2-1 (coordinator decision): the arm snapshot takes ACTIVE call-voice players only, like the live check. */
    const val ARM_SNAPSHOT_ACTIVE_ONLY = true

    /**
     * The ids of [players] that are call voice (and active when [activeOnly]). An idle track kept between calls is not in an
     * active-only snapshot, so it can never make a later call TOO_LATE (A2-1); if such a pre-arm track is then the call's
     * only one, the start goes ahead and G02's verdict reports a lost side (unknown starts, design §5.1 table).
     */
    fun pick(players: List<Player>, activeOnly: Boolean): Set<Int> =
        players.filter { it.voiceCall && (!activeOnly || it.active) }.map { it.piid }.toSet()

    private const val USAGE_VOICE_COMMUNICATION = 2

    /**
     * The audio service's live playback configurations (hidden API, reflection), or null when anything about the lookup fails. Shared by [read] and
     * [VcPlayerUids] so the audio service is reached in ONE place.
     */
    internal fun activeConfigurations(): List<*>? = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "audio")
            ?: return null
        val service = Class.forName("android.media.IAudioService\$Stub")
            .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder) ?: return null
        service.javaClass.getMethod("getActivePlaybackConfigurations").invoke(service) as? List<*>
    }.getOrNull()

    /** [activeOnly]: only tracks that are playing (the live list); the arm snapshot takes every registered one. */
    fun read(activeOnly: Boolean): Set<Int>? = runCatching {
        val list = activeConfigurations() ?: return null
        pick(list.filterNotNull().map { c ->
            val attrs = c.javaClass.getMethod("getAudioAttributes").invoke(c)
            val usage = attrs?.javaClass?.getMethod("getUsage")?.invoke(attrs) as? Int
            val active = runCatching { c.javaClass.getMethod("isActive").invoke(c) as? Boolean }.getOrNull() ?: true
            val piid = c.javaClass.getMethod("getPlayerInterfaceId").invoke(c) as? Int ?: throw IllegalStateException("no player id")
            Player(piid, usage == USAGE_VOICE_COMMUNICATION, active)
        }, activeOnly)
    }.getOrNull()
}
