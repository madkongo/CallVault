/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * Test-only (BabApps #484 F-end): the sinks take a typed line only, so the tests that follow a line's ORDER, count or thread (not
 * its words) tell lines apart by a number. `marker(7)` renders as `7`.
 */
internal fun marker(n: Int): SafeLine = SafeLine.of(DriveLines.ARG_ONLY, Arg.seq(n))

/**
 * Test-only: the two entries that still take foreign RAW text (BabApps #484 F-end), rendered through the real sinks. The redaction
 * tests push their private samples through both, and through AppLogger.redactForReport directly.
 */
internal fun rawSkeletonLine(raw: String): SafeLine = SafeLine.of(DriveLines.ARG_ONLY, Arg.skeleton(raw))

/** [raw] as the message of one logcat line of another process (`threadtime`), shaped as the system report shapes it. */
internal fun rawSystemLine(raw: String): SafeLine =
    SafeLine.of(DriveLines.ARG_ONLY, Arg.systemLine("11-28 12:00:00.000  1234  1235 I ActivityManager: $raw", 10_000, emptySet()))
