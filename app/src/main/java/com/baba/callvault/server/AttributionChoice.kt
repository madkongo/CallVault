/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * Which attribution source [BypassedAudioRecord] hands to `native_setup` (G02-D, design §5). `myAttributionSource()` is public
 * only from Android 13; on 12 it is a hidden test API. The choice is a pure seam so the order is testable on the JVM:
 *
 * 1. Android 13 and later: the public call ([Path.DIRECT]).
 * 2. Android 12: the same method by reflection ([Path.REFLECTED]), when it exists and carries a package.
 * 3. Otherwise (no such method, it threw, no package, or the debug fault forces it): the public 31 builder ([Path.BUILDER]).
 *
 * If the builder also throws, the exception propagates: that is a real Android 12 capture failure, and it is reported by the
 * caller's recovery log, never shipped around.
 */
internal object AttributionChoice {

    /** The three ways a source is obtained. */
    enum class Path(val word: String) { DIRECT("direct"), REFLECTED("reflected"), BUILDER("builder") }

    internal class Chosen<T : Any>(val source: T, val path: Path)

    fun <T : Any> choose(
        isTiramisuOrLater: Boolean,
        forceFallback: Boolean,
        direct: () -> T,
        reflected: () -> T?,
        hasPackage: (T) -> Boolean,
        builder: () -> T,
    ): Chosen<T> {
        if (isTiramisuOrLater && !forceFallback) return Chosen(direct(), Path.DIRECT)
        if (!forceFallback) {
            val found = runCatching(reflected).getOrNull()
            if (found != null && hasPackage(found)) return Chosen(found, Path.REFLECTED)
        }
        return Chosen(builder(), Path.BUILDER)
    }
}
