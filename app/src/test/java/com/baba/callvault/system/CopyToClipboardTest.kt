/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system

import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast

/** One clipboard helper for every copy button (BabApps #445, #332): same clip, caller-chosen confirmation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CopyToClipboardTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun copiedText(): String? =
        context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()

    @Test
    fun `without a message the general confirmation is shown and the text is on the clipboard`() {
        context.copyToClipboard("label", "the text")
        ShadowLooper.idleMainLooper()

        assertEquals("the text", copiedText())
        assertEquals(context.getString(R.string.general_copied_to_clipboard), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a message replaces the general confirmation and the clip is unchanged`() {
        context.copyToClipboard("USDT TON", "UQ-address", "Address copied")
        ShadowLooper.idleMainLooper()

        assertEquals("UQ-address", copiedText())
        assertEquals("Address copied", ShadowToast.getTextOfLatestToast())
        assertEquals("USDT TON", context.getSystemService(ClipboardManager::class.java).primaryClip?.description?.label)
    }
}
