/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.guards.GuardKit
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.SafeLogStart
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-B2 F0b (BabApps #484, F0a r1 L5 carry, design W3-G12B2 §1.2): the salt and the vocabulary are installed at APP start and
 * at no other start. A test that fails if any step is skipped: it runs the REAL `AppLogger.init` (the call
 * `CallVaultApplication.onCreate` makes) and then asks the safe-log API what a log line would print.
 * - the salt is installed: a key is not `k:?`;
 * - the vocabulary is installed and bundled: a framework word is kept, a name is not;
 * - a tampered asset is said once on an always-on line (Q5), by the writer that drains `Vocabulary.takeProblem()`;
 * - the report never holds the salt;
 * - the recorder (app_process, Shizuku user service) installs neither: keys print `k:?`, skeletons print placeholders.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafeLogStartTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")
    private val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
    private val originalReader = SafeLogStart.assetReader
    private val originalSaltReader = SafeLogStart.saltReader

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        shared.delete()
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
        SafeLogStart.resetForTest()
    }

    @After
    fun tearDown() {
        SafeLogStart.saltReader = originalSaltReader
        Thread.setDefaultUncaughtExceptionHandler(originalHandler)
        SafeLogStart.assetReader = originalReader
        LogSalt.resetForTest()
        Vocabulary.resetForTest()
        AlwaysOnWriter.resetForTest()
        shared.delete()
    }

    /** The app's start: the real AppLogger.init, then the background step it launches. */
    private fun startApp() {
        // A fresh install's first start creates the salt in the app's preferences; AppLogger caches it per process, so the test makes it.
        com.baba.callvault.data.AppPreferences(app).getLogPseudonymSalt()
        AppLogger.init(app)
        runBlocking { withTimeout(20_000L) { SafeLogStart.lastJob?.join() } }
        AlwaysOnWriter.drainForTest()
    }

    @Test
    fun `the app start installs the salt, so a key is a token and not k-question-mark`() {
        startApp()
        val key = Arg.key("0544557278").render()
        assertTrue(key, key.startsWith("k:") && key != "k:?" && key.length == "k:".length + 16)
        assertEquals("the same value, the same token", key, Arg.key("0544557278").render())
    }

    @Test
    fun `the app start installs the bundled vocabulary, so a framework word is kept and a name is not`() {
        startApp()
        assertEquals("connected", Arg.skeleton("connected").render())
        assertFalse(Arg.skeleton("Dana connected").render().contains("Dana"))
        assertTrue(Vocabulary.installed().bundled)
        assertTrue(Vocabulary.installed().size > 9_000)
    }

    @Test
    fun `a tampered asset is said once on an always-on line, and the skeleton falls back to placeholders`() {
        SafeLogStart.assetReader = { "tampered".toByteArray() }
        startApp()
        val said = "framework vocabulary not used: its hash does not match this build (8 bytes); skeletons print placeholders only"
        assertEquals(1, shared.readLines().count { it.endsWith(said) })
        // Said once: draining again writes nothing more.
        SafeLogStart.drainProblem(app)
        AlwaysOnWriter.drainForTest()
        assertEquals(1, shared.readLines().count { it.endsWith(said) })
        assertFalse(Vocabulary.installed().bundled)
        assertFalse(Arg.skeleton("connected").render() == "connected")
    }

    @Test
    fun `an asset that cannot be read is said once too`() {
        SafeLogStart.assetReader = { throw java.io.FileNotFoundException("no such asset") }
        startApp()
        val lines = shared.readLines().filter { it.contains("framework vocabulary not used: its asset could not be read") }
        assertEquals(lines.toString(), 1, lines.size)
        assertTrue(lines.single(), lines.single().endsWith("(FileNotFoundException); skeletons print placeholders only"))
        assertFalse(lines.single().contains("no such asset"))
    }

    @Test
    fun `the salt never appears in the always-on file or in a rendered line`() {
        startApp()
        val salt = AppLogger.logSaltOf(app)
        assertTrue("the app start created a salt", salt.length >= 8)
        val rendered = listOf(Arg.key("x"), Arg.pkg("com.bank.app"), Arg.id(42L)).map { it.render() }
        com.baba.callvault.integrations.adb.UsbDebuggingEvents.record(app, SafeLine.of(com.baba.callvault.utils.safelog.templates.WriterLines.VOCABULARY_HASH_MISMATCH, Arg.count(1)))
        AlwaysOnWriter.drainForTest()
        (rendered + shared.readText()).forEach { assertFalse(it, it.contains(salt)) }
    }

    @Test
    fun `the recorder installs nothing, so keys print k-question-mark and skeletons print placeholders`() {
        // No SafeLogStart here: this is what app_process and the Shizuku user service run with.
        assertEquals("k:?", Arg.key("x").render())
        assertFalse(Arg.skeleton("connected").render() == "connected")
        // And no file the recorder runs from starts the safe-log pieces.
        val server = GuardKit.mainSources().filter { it.first.startsWith("server/") }
        assertTrue(server.size > 20)
        val offenders = server.filter { (_, s) -> Regex("""\b(?:SafeLogStart|LogSalt\s*\.\s*install|Vocabulary\s*\.\s*install|AppLogger\s*\.\s*init)\b""").containsMatchIn(GuardKit.clean(s).masked) }.map { it.first }
        assertEquals(emptyList<String>(), offenders)
        // The recorder's start code says so (design F0a r1 L5.2), where a reader will meet it.
        listOf("server/RecorderServer.kt", "server/RecorderUserService.kt").forEach { path ->
            val text = server.first { it.first == path }.second
            assertTrue("$path must say it installs no salt and no vocabulary", text.contains("installs no LogSalt and no Vocabulary"))
        }
    }

    @Test
    fun `only the app start installs, and the install sites list says so`() {
        val sites = File(GuardKit.moduleDir, "src/test/resources/guard-sites/SafeLogInstallSites.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore('\t') }
        assertEquals(listOf("main/system/diagnostics/SafeLogStart.kt"), sites)
        val appInit = GuardKit.mainSources().first { it.first == "utils/AppLogger.kt" }.second
        val body = GuardKit.clean(appInit).masked.let { m ->
            val at = m.indexOf("fun init(context: Context)")
            m.substring(at, GuardKit.matching(m, m.indexOf('{', at)) + 1)
        }
        assertTrue("AppLogger.init must call SafeLogStart.atAppStart", Regex("""SafeLogStart\s*\.\s*atAppStart\s*\(""").containsMatchIn(body))
    }

    // ---- a salt that does not install (security review L1, F0b r2) ----

    @Test
    fun `a blank salt is said once on an always-on line and counted`() {
        SafeLogStart.saltReader = { "" }
        startApp()
        val said = "log salt not installed: this install's salt could not be read; keys print k:? until the next start"
        assertEquals(shared.readText(), 1, shared.readLines().count { it.endsWith(said) })
        assertEquals("k:?", Arg.key("0544557278").render())
        assertEquals(1, SafeLogStart.saltFailures.get())
        // A second start in the same process counts again but does not say it twice.
        SafeLogStart.atAppStart(app, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        AlwaysOnWriter.drainForTest()
        assertEquals(2, SafeLogStart.saltFailures.get())
        assertEquals(1, shared.readLines().count { it.endsWith(said) })
    }

    @Test
    fun `an installed salt says nothing and counts nothing`() {
        startApp()
        assertEquals(0, SafeLogStart.saltFailures.get())
        assertFalse(shared.exists() && shared.readText().contains("log salt not installed"))
    }

    // ---- CallVaultApplication starts the log (security review L2, F0b r2) ----

    /** The brace-matched body of `onCreate`; the check that it starts the log in the main process only, after the :drive return. */
    fun appStartProblems(source: String): List<String> {
        val m = GuardKit.clean(source).masked
        val fn = Regex("""\bfun\s+onCreate\s*\(\s*\)""").find(m) ?: return listOf("no onCreate")
        val open = m.indexOf('{', fn.range.last)
        val body = m.substring(open, GuardKit.matching(m, open) + 1)
        val copier = body.indexOf("isCopierProcess")
        if (copier < 0) return listOf("onCreate has no :drive early return")
        val branchOpen = body.indexOf('{', copier)
        val branchClose = GuardKit.matching(body, branchOpen)
        if (!body.substring(branchOpen, branchClose).contains("return")) return listOf("the :drive branch does not return")
        val init = Regex("""\bAppLogger\s*\.\s*init\s*\(""").find(body) ?: return listOf("onCreate never calls AppLogger.init")
        return if (init.range.first > branchClose) emptyList() else listOf("AppLogger.init is not after the :drive branch's return")
    }

    @Test
    fun `CallVaultApplication onCreate starts AppLogger, which starts the safe-log pieces, in the main process only`() {
        val source = GuardKit.mainSources().first { it.first == "CallVaultApplication.kt" }.second
        assertEquals(emptyList<String>(), appStartProblems(source))
    }

    @Test
    fun `the application start check sees a missing, a misplaced and an early log start`() {
        val q = '"'
        fun app(body: String) = "class CallVaultApplication : Application() {\n    override fun onCreate() {\n$body\n    }\n}"
        val copier = "        if (isCopierProcess(Application.getProcessName())) {\n            record(${q}x$q)\n            return\n        }"
        assertEquals(emptyList<String>(), appStartProblems(app("$copier\n        AppLogger.init(applicationContext)")))
        assertTrue("no init at all", appStartProblems(app(copier)).isNotEmpty())
        assertTrue("init before the :drive return", appStartProblems(app("        AppLogger.init(applicationContext)\n$copier")).isNotEmpty())
        assertTrue("init only inside the :drive branch", appStartProblems(app("        if (isCopierProcess(n)) {\n            AppLogger.init(applicationContext)\n            return\n        }")).isNotEmpty())
        assertTrue("init only in a comment", appStartProblems(app("$copier\n        // AppLogger.init(applicationContext)")).isNotEmpty())
        assertTrue("no onCreate", appStartProblems("class CallVaultApplication : Application()").isNotEmpty())
    }
}
