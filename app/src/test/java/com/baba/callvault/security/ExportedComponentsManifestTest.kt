/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * W3-G13 §2.4 and §2.7 (N2-094, NEW-1), read from the manifests themselves (parsed as XML, no text window):
 * - the recorder provider stays exported (the shell daemon must reach it) and is guarded by INTERACT_ACROSS_USERS_FULL,
 *   the same signature permission as Shizuku's provider: shell holds it, root bypasses it, our own uid always passes;
 * - `usesCleartextTraffic` stays true (#67: the user's own http server), narrowed in code by HttpsOnly;
 * - every exported receiver of the debug manifest is guarded by DUMP, which only shell and root hold (`am broadcast`).
 */
class ExportedComponentsManifestTest {

    private fun manifest(relative: String): Element {
        val moduleDir = listOf(File("."), File("app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
        val file = File(moduleDir, relative)
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(file).documentElement
    }

    private fun Element.children(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.android(name: String): String = getAttributeNS(ANDROID_NS, name)

    @Test
    fun `the recorder provider is exported and guarded by INTERACT_ACROSS_USERS_FULL`() {
        val provider = manifest("src/main/AndroidManifest.xml").children("provider")
            .single { it.android("name") == ".server.RecorderBinderProvider" }

        assertEquals("true", provider.android("exported"))
        assertEquals("android.permission.INTERACT_ACROSS_USERS_FULL", provider.android("permission"))
    }

    @Test
    fun `cleartext stays allowed in the manifest for the user's own http server`() {
        val application = manifest("src/main/AndroidManifest.xml").children("application").single()

        assertEquals("true", application.android("usesCleartextTraffic"))
    }

    @Test
    fun `every exported debug receiver needs DUMP`() {
        val receivers = manifest("src/debug/AndroidManifest.xml").children("receiver").filter { it.android("exported") == "true" }
        val expected = setOf(
            "com.baba.callvault.debug.StuckMicDebugReceiver",
            "com.baba.callvault.debug.A17WriteBlockDebugReceiver",
            "com.baba.callvault.debug.AutoBlockerDebugReceiver",
            "com.baba.callvault.debug.UserDataDebugReceiver",
        )

        assertTrue(receivers.map { it.android("name") }.toSet().containsAll(expected))
        for (r in receivers) assertEquals(r.android("name"), "android.permission.DUMP", r.android("permission"))
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
