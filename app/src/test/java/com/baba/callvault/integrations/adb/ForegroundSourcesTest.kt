/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Foreground read for audit #10: recorder binder first (survives adbd), then usage stats, then the shell. */
class ForegroundSourcesTest {

    @Test fun `the first source that answers wins and is named`() {
        val calls = mutableListOf<String>()
        val r = ForegroundSources.firstAnswer(
            listOf(
                "recorder" to { calls += "recorder"; null },
                "usage stats" to { calls += "usage"; "com.android.settings" },
                "shell" to { calls += "shell"; "x" },
            ),
        )
        assertEquals(ForegroundRead("com.android.settings", "usage stats"), r)
        assertEquals(listOf("recorder", "usage"), calls)
    }

    @Test fun `blank answers and throwing sources are skipped`() {
        val r = ForegroundSources.firstAnswer(
            listOf("recorder" to { throw RuntimeException("x") }, "usage stats" to { " " }, "shell" to { "com.whatsapp" }),
        )
        assertEquals(ForegroundRead("com.whatsapp", "shell"), r)
    }

    @Test fun `nothing answering is unreadable`() {
        assertEquals(ForegroundRead(null, "none"), ForegroundSources.firstAnswer(listOf("recorder" to { null })))
    }

    @Test fun `the recorder reads a component as its package`() {
        val t = com.baba.callvault.server.TopActivityReaderTestAccess
        assertEquals("com.android.settings", t.packageFromComponent("com.android.settings/.SubSettings"))
        assertEquals("com.whatsapp", t.packageFromComponent("ComponentInfo{com.whatsapp/com.whatsapp.Main}"))
        assertEquals("com.whatsapp", t.packageFromComponent("ComponentName{com.whatsapp/com.whatsapp.Main}"))
        assertNull(t.packageFromComponent(null))
        assertNull(t.packageFromComponent("garbage"))
    }

    private fun src(rel: String) = listOf("src/main/java/com/baba/callvault/$rel", "app/src/main/java/com/baba/callvault/$rel")
        .map(::File).first { it.exists() }.readText()

    @Test fun `the recorder answers the new key and the app asks the recorder first and logs the source`() {
        assertTrue(src("server/RecorderServiceImpl.kt").contains("TopActivityReader.DUMP_KEY"))
        val reader = src("integrations/adb/ForegroundAtOffReader.kt")
        val order = listOf("\"recorder\"", "\"usage stats\"", "\"shell\"").map { reader.indexOf(it) }
        assertTrue(order.toString(), order.all { it >= 0 } && order == order.sorted())
        assertTrue(src("services/recording/DaemonKeepAliveService.kt").contains("source="))
    }
}
