/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.CaptureRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G12-A1 (#278, design §2.3's RouteRead table, §9 RouteReadTest): every row, read from the recorder's real line builders. */
class RouteReadTest {

    @Test
    fun `no answer`() = assertEquals("unknown (no answer)", RouteRead.of(null))

    @Test
    fun `an empty answer or one with no path line`() {
        assertEquals("not reported (older recorder or app-call mix)", RouteRead.of(""))
        assertEquals("not reported (older recorder or app-call mix)", RouteRead.of("capture levels: 2ch\nfinish id=9 state=FINALISED"))
    }

    @Test
    fun direct() = assertEquals("direct", RouteRead.of(CaptureRoute.direct() + "\ncapture levels: x"))

    @Test
    fun `scrcpy, direct not supported`() = assertEquals("scrcpy (direct not supported)", RouteRead.of(CaptureRoute.scrcpyDirectUnsupported()))

    @Test
    fun `scrcpy after a direct failure keeps the class and cuts the message`() {
        val line = CaptureRoute.scrcpyAfterDirectFailure(IllegalStateException("startRecording() called on an uninitialized AudioRecord for Sara"))
        val read = RouteRead.of(line)
        assertEquals("scrcpy (direct failed: IllegalStateException)", read)
        assertFalse(read.contains("Sara"))
        assertEquals("scrcpy (direct failed: SecurityException)", RouteRead.of(CaptureRoute.scrcpyAfterDirectFailure(SecurityException())))
    }

    @Test
    fun `a path line in a shape not listed`() {
        assertEquals("unrecognised", RouteRead.of("path=something new"))
        assertEquals("scrcpy (direct failed: unrecognised)", RouteRead.of("path=scrcpy (direct failed: two words: x)"))
    }

    @Test
    fun `two path lines - the first, and the count of the rest`() =
        assertEquals("direct (+1 more)", RouteRead.of(CaptureRoute.direct() + "\n" + CaptureRoute.scrcpyDirectUnsupported()))

    @Test
    fun `the verdict's path word follows the recorder's own first path line, scrcpy after a failed direct start is not direct`() {
        assertTrue(RouteRead.tookScrcpy(CaptureRoute.scrcpyAfterDirectFailure(IllegalStateException("x"))))
        assertTrue(RouteRead.tookScrcpy("capture levels: x\n" + CaptureRoute.scrcpyDirectUnsupported()))
        assertTrue(RouteRead.tookScrcpy(CaptureRoute.scrcpyRefused()))
        assertFalse(RouteRead.tookScrcpy(CaptureRoute.direct() + "\ncapture levels: x"))
        assertFalse("no answer is not a fallback", RouteRead.tookScrcpy(null))
        assertFalse("no path line is not a fallback", RouteRead.tookScrcpy("capture levels: x"))
    }
}
