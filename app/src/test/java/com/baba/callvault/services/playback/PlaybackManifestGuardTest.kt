/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.playback

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The manifest side of the playback notice (BabApps #536, design §5 and §7.4): what is declared, and what must never be. */
class PlaybackManifestGuardTest {

    private val manifest: String = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
        .first { it.isFile }.readText()

    private fun element(tag: String, name: String): String {
        val start = manifest.indexOf("<$tag").let { first ->
            var at = first
            while (at >= 0 && !manifest.substring(at, manifest.indexOf('>', at)).contains("android:name=\"$name\"")) at = manifest.indexOf("<$tag", at + 1)
            at
        }
        assertTrue("$tag $name is declared", start >= 0)
        val close = Regex("/>|</$tag>").find(manifest, start)!!
        return manifest.substring(start, close.range.last + 1)
    }

    @Test
    fun the_service_is_a_private_mediaPlayback_service_in_the_main_process() {
        val service = element("service", ".services.playback.PlaybackNoticeService")
        assertTrue(service, service.contains("android:exported=\"false\""))
        assertTrue(service, service.contains("android:foregroundServiceType=\"mediaPlayback\""))
        assertFalse("no intent filter", service.contains("<intent-filter"))
        assertFalse("same process as the player and the merge hook", service.contains("android:process"))
    }

    @Test
    fun the_permission_is_declared() {
        assertTrue(manifest.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"))
    }

    @Test
    fun the_action_receiver_is_not_exported() {
        assertTrue(element("receiver", ".services.playback.PlaybackActionReceiver").contains("android:exported=\"false\""))
    }

    @Test
    fun nothing_lets_another_app_browse_or_resume_a_call_recording() {
        assertFalse("no MediaBrowserService", manifest.contains("android.media.browse.MediaBrowserService"))
        assertFalse("no media-button receiver", manifest.contains("android.intent.action.MEDIA_BUTTON"))
        assertEquals("one mediaPlayback service", 1, Regex("foregroundServiceType=\"mediaPlayback\"").findAll(manifest).count())
    }
}
