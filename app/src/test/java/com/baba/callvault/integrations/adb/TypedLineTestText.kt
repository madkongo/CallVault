/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Test-only: the ledger tests write a wish with a plain sentence. The production ledger takes a typed reason only (BabApps #484 F-end
 * deleted its String forms), so a test sentence goes through [WdWords.why]: a sentence of the closed table is kept, any other reads `<other>`.
 */
internal fun WdLedger.setWish(wish: UserWdWish, why: String) = setWish(wish, WdWords.why(why))

internal fun WdLedger.setWishIf(expected: UserWdWish, wish: UserWdWish, why: String): Boolean = setWishIf(expected, wish, WdWords.why(why))

internal fun WdLedger.endAskingBackToBefore(why: String): Boolean = endAskingBackToBefore(WdWords.why(why))

/** Test-only: the join-toggle recovery's note as text; the production function returns the typed line only. */
internal fun AdbShell.recoverInterruptedJoinToggle(context: android.content.Context, adbMode: Boolean = true, onAndroidRefused: () -> Unit = {}): String? =
    recoverInterruptedJoinToggleLine(context, adbMode, onAndroidRefused)?.render()
