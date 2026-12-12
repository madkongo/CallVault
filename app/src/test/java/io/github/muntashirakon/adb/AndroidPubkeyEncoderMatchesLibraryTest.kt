/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package io.github.muntashirakon.adb

import com.baba.callvault.integrations.adb.AndroidPubkeyEncoder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import org.junit.Assert.assertEquals
import org.junit.Test

/** In the library's own package, so its package-private encoder can be the reference: ours must give the same bytes (BabApps #496). */
class AndroidPubkeyEncoderMatchesLibraryTest {
    @Test
    fun ourEncodingEqualsTheLibrarysOnRandomKeys() {
        repeat(3) {
            val pub = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public as RSAPublicKey
            val theirs = String(java.util.Base64.getEncoder().encode(AndroidPubkey.encode(pub)))
            assertEquals(theirs, AndroidPubkeyEncoder.base64(pub))
        }
    }
}
