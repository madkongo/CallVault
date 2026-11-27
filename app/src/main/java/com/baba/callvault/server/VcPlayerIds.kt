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
    private const val USAGE_VOICE_COMMUNICATION = 2

    /** [activeOnly]: only tracks that are playing (the live list); the arm snapshot takes every registered one. */
    fun read(activeOnly: Boolean): Set<Int>? = runCatching {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "audio")
            ?: return null
        val service = Class.forName("android.media.IAudioService\$Stub")
            .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder) ?: return null
        val list = service.javaClass.getMethod("getActivePlaybackConfigurations").invoke(service) as? List<*> ?: return null
        list.filterNotNull().mapNotNull { c ->
            val attrs = c.javaClass.getMethod("getAudioAttributes").invoke(c)
            val usage = attrs?.javaClass?.getMethod("getUsage")?.invoke(attrs) as? Int
            if (usage != USAGE_VOICE_COMMUNICATION) return@mapNotNull null
            if (activeOnly && (runCatching { c.javaClass.getMethod("isActive").invoke(c) as? Boolean }.getOrNull() == false)) return@mapNotNull null
            c.javaClass.getMethod("getPlayerInterfaceId").invoke(c) as? Int ?: throw IllegalStateException("no player id")
        }.toSet()
    }.getOrNull()
}
