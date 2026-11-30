/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.ProbeEnv

/** The real environment with only the boot count fixed: [Settings.Global.BOOT_COUNT] is not a value a unit test can set. */
internal class ShizukuProbeEnvForTest(private val real: ShizukuProbeEnv, private val boot: Int) : ProbeEnv by real {
    override fun bootCount(): Int = boot
}
