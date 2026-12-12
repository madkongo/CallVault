/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

/**
 * The one test every walk of a SAF folder applies before it treats a name as audio (G16 §2.4, r3 N3).
 *
 * A dot-name is hidden (Hide Recordings' `.nomedia`, and the publish's own `.<base>.cvpart.<ext>` staging document), and a
 * `.cvpart` name is a staging document (the Drive copier's `x.cvpart.ogg`, or ours). Neither is ever a recording: never catalogued,
 * never paired for a rename, never uploaded, never deleted as one. Guard: `NoStagingInWalksTest`.
 */
object RecordingNames {
    fun isNeverARecording(name: String): Boolean = name.startsWith(".") || CloudCopyPolicy.isStagingName(name)

    /** The publish's hidden staging name for [fileName]: `a.ogg` → `.a.cvpart.ogg` (the marker before the extension). */
    fun hiddenStagingName(fileName: String): String = "." + CloudCopyPolicy.stagingNameFor(fileName)

    /** Whether [name] is one of the publish's hidden staging names (a provider may number it: `.a.cvpart (1).ogg`). */
    fun isHiddenStaging(name: String): Boolean = name.startsWith(".") && CloudCopyPolicy.isStagingName(name)
}
