/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.integrations.scrcpy

import com.baba.callvault.data.AppPreferences

/**
 * ONE reader for the stored codec and source (G09-A N3, design 2.5): the engine, the app-call coordinator, the sidecar, the
 * free-space check and the Settings rows all resolve through here, so the row shows what the engine records. Pure; never throws.
 *
 * A key this version does not know is [Kind.UNKNOWN] and resolves to the default (`DefaultsValue`), never a literal. A known
 * source that is debug-only or outside this API is [Kind.NOT_OFFERED]: it is used as stored, as before, and shown as itself.
 */
object AudioSettingResolver {

    enum class Kind { KNOWN, NOT_OFFERED, UNKNOWN }

    data class Resolved<T>(val value: T, val kind: Kind)

    fun codec(storedKey: String?): Resolved<ScrcpyAudioCodec> {
        val found = ScrcpyAudioCodec.entries.firstOrNull { it.cliKey == storedKey }
        return if (found != null) Resolved(found, Kind.KNOWN)
        else Resolved(ScrcpyAudioCodec.entries.first { it.cliKey == AppPreferences.DefaultsValue.AUDIO_CODEC }, Kind.UNKNOWN)
    }

    fun source(storedKey: String?, sdk: Int): Resolved<ScrcpyAudioSource> {
        val found = ScrcpyAudioSource.entries.firstOrNull { it.cliKey == storedKey }
            ?: return Resolved(ScrcpyAudioSource.entries.first { it.cliKey == AppPreferences.DefaultsValue.AUDIO_SOURCE }, Kind.UNKNOWN)
        val offered = !found.isDebugOnly && sdk >= found.minApi && (found.maxApi == null || sdk <= found.maxApi)
        return Resolved(found, if (offered) Kind.KNOWN else Kind.NOT_OFFERED)
    }
}
