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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #484, R1 round 2: the failed direct start's class, as the recorder reports it, reads as its simple name for every
 * class the recorder can report on that route (a closed table, no class lookup by name). Built from the recorder's own line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RouteReadClassesTest {

    private fun actual(error: Throwable) = RouteRead.arg(CaptureRoute.scrcpyAfterDirectFailure(error)).render()

    @Test
    fun `a nested platform class reads as its simple name`() {
        val codec = android.media.MediaCodec.CodecException::class.java.simpleName
        assertEquals("CodecException", codec)
        assertEquals("scrcpy (direct failed: CodecException)", RouteRead.arg("path=scrcpy (direct failed: MediaCodec\$CodecException)").render())
    }

    @Test
    fun `our own class and a kotlin class read as their simple names`() {
        assertEquals("scrcpy (direct failed: ChannelFieldsMissing)", RouteRead.arg("path=scrcpy (direct failed: ChannelFieldsMissing: missing: mChannelMasks)").render())
        assertEquals("scrcpy (direct failed: NotImplementedError)", actual(NotImplementedError()))
    }
}
