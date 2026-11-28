/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

/**
 * G12-B round 2 (review S-M3, L2): an always-on line names a failure by its class and its errno, never its message, which
 * holds the path and so the call's title.
 */
class FailureClassTest {

    @Test
    fun theClassAndTheErrnoOnly() {
        val full = IOException("write failed: ENOSPC (No space left on device) /storage/emulated/0/Recordings/Call with Dana.ogg")
        assertEquals("IOException (errno 28 ENOSPC)", CallEndLog.failureClass(full))
        assertEquals("IOException (errno 28 ENOSPC)", CallEndLog.describe(full))
        val wrapped = IllegalStateException("copy of Dana's call", FileNotFoundException("/x/Dana.ogg: open failed: EACCES (Permission denied)"))
        assertEquals("IllegalStateException (errno 13 EACCES)", CallEndLog.failureClass(wrapped))
        assertEquals("IllegalStateException", CallEndLog.describe(IllegalStateException("Dana Cohen 0544557278")))
        // A word that only looks like an errno is not one.
        assertEquals("IOException", CallEndLog.failureClass(IOException("EDANA happened")))
    }
}
