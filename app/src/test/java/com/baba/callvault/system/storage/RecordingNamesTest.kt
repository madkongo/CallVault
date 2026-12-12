/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G16 §2.4 T11 row (r3 N3): the publish's hidden staging name and every dot or staging name are never a recording. */
class RecordingNamesTest {
    @Test
    fun `hidden and staging names are never recordings, ordinary names are`() {
        assertTrue(RecordingNames.isNeverARecording(".x.cvpart.ogg"))
        assertTrue(RecordingNames.isNeverARecording(".x.cvpart (1).ogg"))
        assertTrue(RecordingNames.isNeverARecording("x.cvpart.ogg"))
        assertTrue(RecordingNames.isNeverARecording(".nomedia"))
        assertFalse(RecordingNames.isNeverARecording("20261127_100000.000+0200_in.ogg"))
    }

    @Test
    fun `the hidden staging name keeps the extension last`() {
        assertEquals(".a.cvpart.ogg", RecordingNames.hiddenStagingName("a.ogg"))
        assertTrue(RecordingNames.isHiddenStaging(".a.cvpart.ogg"))
        assertFalse(RecordingNames.isHiddenStaging("a.cvpart.ogg"))
    }
}
