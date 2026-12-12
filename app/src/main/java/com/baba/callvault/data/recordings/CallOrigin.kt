/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import java.util.Locale

/**
 * Where a listed call came from: one answer for the row's label, the app filter and the badge (N2-141, #428 part 4; G11 design note §3.4).
 *
 * Not [com.baba.callvault.data.recordings.db.RecordingOrigin], which says who WROTE a catalogued file; this says what kind of call the
 * file holds. The note called this type `RecordingOrigin`; that name is taken by the catalog's enum in the sibling package.
 *
 * - [Phone]: a carrier call.
 * - [App]: a call in a named app; [App.label] is what the file carries (an app renamed between recordings is two origins).
 * - [UnnamedApp]: an app call whose file names no app.
 * - [Imported]: the user's own audio brought in, never a call.
 */
sealed interface CallOrigin {

    /** The stable string the remembered filter stores and the chip row matches on. An app key ignores case and outer spaces. */
    val key: String

    data object Phone : CallOrigin { override val key: String = "phone" }

    data class App(val label: String) : CallOrigin {
        override val key: String get() = APP_KEY_PREFIX + label.trim().lowercase(Locale.ROOT)
    }

    data object UnnamedApp : CallOrigin { override val key: String = "other" }

    data object Imported : CallOrigin { override val key: String = "imported" }

    companion object {
        private const val APP_KEY_PREFIX = "app:"

        /** The origin of one row. [isImported] is the row's own flag; the name is checked too, so a row built without it still answers right. */
        fun of(displayName: String, voipApp: String?, isImported: Boolean): CallOrigin = when {
            isImported || ImportedRecording.isImported(displayName) -> Imported
            !voipApp.isNullOrBlank() -> App(voipApp.trim())
            RecordingsRepository.isCarrierCall(displayName) -> Phone
            else -> UnnamedApp
        }

        fun of(item: RecordingsRepository.RecordingItem): CallOrigin = of(item.displayName, item.voipApp, item.isImported)
    }
}
