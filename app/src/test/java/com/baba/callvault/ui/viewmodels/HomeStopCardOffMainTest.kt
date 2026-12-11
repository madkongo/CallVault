/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G07-D repair r1: the system exit history (a binder read), the package lookups and the prefs load behind the "you stopped
 * CallVault" card must never run on the main thread. `refresh()` runs on main, so it must not call `cardStopAt`; the call
 * sits inside `withContext(Dispatchers.IO)`. A source check, because HomeViewModel needs the whole app graph.
 */
class HomeStopCardOffMainTest {

    private val home = File("src/main/java/com/baba/callvault/ui/viewmodels/HomeViewModel.kt").readText()
    private val notice = File("src/main/java/com/baba/callvault/system/health/UserStopNotice.kt").readText()

    private fun body(src: String, name: String): String {
        val start = Regex("""fun $name\(""").find(src)!!.range.first
        val open = src.indexOf('{', start)
        var depth = 0
        for (i in open until src.length) {
            if (src[i] == '{') depth++ else if (src[i] == '}') { depth--; if (depth == 0) return src.substring(open, i + 1) }
        }
        error("unbalanced $name")
    }

    @Test
    fun `refresh does not read the exit history on the main thread`() {
        assertFalse(body(home, "refresh"), body(home, "refresh").contains("cardStopAt("))
    }

    @Test
    fun `every cardStopAt call in Home sits inside withContext IO`() {
        val calls = Regex("""cardStopAt\(""").findAll(home).map { it.range.first }.toList()
        assertTrue("the card must still be read", calls.isNotEmpty())
        for (at in calls) {
            val before = home.substring(maxOf(0, at - 200), at)
            assertTrue("cardStopAt outside withContext(Dispatchers.IO): $before", before.contains("withContext(Dispatchers.IO)"))
        }
    }

    @Test
    fun `cardStopAt keeps the force-stop card exclusion`() {
        assertTrue(body(notice, "cardStopAt").contains("forceStopCardShowing"))
    }

    @Test
    fun `a dismissal invalidates a reload that is still reading, so the card cannot come back`() {
        assertTrue(body(home, "dismissStoppedByUserCard"), body(home, "dismissStoppedByUserCard").contains("stopCardLatest.start()"))
        val reload = body(home, "reloadStoppedByUserCard")
        assertTrue(reload, reload.contains("stopCardLatest.start()") && reload.contains("stopCardLatest.finish("))
        assertFalse("the reload may no longer publish straight into the state", reload.contains("_uiState.update"))
    }
}
