/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

/** Which surface posted a recorder-down alert (design W3-G07 §3.1); named on its always-on line. */
enum class DownSource { BOOT, BOOT_HELD, SHIZUKU_DIED, SHIZUKU_NO_BIND }
