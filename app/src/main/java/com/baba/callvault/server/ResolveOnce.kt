/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * A reflective lookup tried once per process, "absent" included (G03-A r2, A1-2): AOSP's IAudioService has no
 * `getModeOwnerUid`, so looking for it on every identity read only paid for the same NoSuchMethodException.
 */
internal class ResolveOnce<T : Any>(private val lookup: () -> T?) {
    private val value: T? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { runCatching(lookup).getOrNull() }

    fun get(): T? = value
}
