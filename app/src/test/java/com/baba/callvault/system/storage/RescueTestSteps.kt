/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.SafeLine
import android.net.Uri

/** The rescue tests' after-save steps: only the route (the Drive hand-off) is observed; health can go to the real one. */
class RescueTestSteps(
    private val onRoute: (String, Uri, String) -> Unit = { _, _, _ -> },
    private val health: SavedCallSteps.Steps? = null,
) : SavedCallSteps.Steps {
    val lines = ArrayList<String>()
    override fun routeSidecar(name: String) {}
    override fun transcribe(name: String) {}
    override fun waveform(name: String, uri: Uri) {}
    override suspend fun storeLength(name: String, uri: Uri) {}
    override fun recordHealth(saved: SavedCallSteps.Saved) { health?.recordHealth(saved) }
    override fun route(uri: Uri, name: String, mimeType: String) = onRoute(name, uri, mimeType)
    override fun ask(name: String) {}
    override fun record(line: SafeLine) { lines += line.render() }
}
