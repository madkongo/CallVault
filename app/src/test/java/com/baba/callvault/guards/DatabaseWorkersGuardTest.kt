/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.guards

import com.baba.callvault.data.NewerDataSkips
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G17-C (design W3-G17 §14.1 `DatabaseWorkersGuardTest`, design review r2 M5-5, carry "coverage"): while a database is newer than
 * this build, nothing may reach it unguarded.
 * - Workers: every `Worker`/`CoroutineWorker` class in main is classified ONCE in [NewerDataSkips]: SKIP (the central factory
 *   replaces it with a success while the data is newer) or RUN (publishers and database-free workers). A new worker fails here
 *   until someone decides which.
 * - Activities: every `<activity>` in the manifest reads the start-screen gate (`NewerDataGate`) before it draws anything.
 * - Receivers, services and providers: every one in the manifest has a row in guard-sites/NewerDataComponents.tsv saying how a
 *   refused database reaches it (NO_DB, or CONTAINED with the containing line). A new component fails here until classified.
 * - The factory is installed: the Application is the WorkManager Configuration.Provider and the default initializer is removed.
 */
class DatabaseWorkersGuardTest {

    object Scanner {
        private val classDecl = Regex("""\bclass\s+(\w+)\b""")
        private val workerBase = Regex("""(?:^|[\s:,])(?:CoroutineWorker|Worker|ListenableWorker)\s*\(""")

        /** The simple names of the classes in [src] whose declaration header extends a WorkManager worker. */
        fun workers(src: String): List<String> {
            val m = GuardKit.clean(src).masked
            return classDecl.findAll(m).mapNotNull { match ->
                val headerEnd = m.indexOf('{', match.range.last).let { if (it < 0) m.length else it }
                val header = m.substring(match.range.last + 1, headerEnd)
                match.groupValues[1].takeIf { workerBase.containsMatchIn(header) }
            }.toList()
        }

        private val component = Regex("""<(activity|service|receiver|provider)\b[^>]*?android:name="([^"]+)"""", RegexOption.DOT_MATCHES_ALL)

        fun components(manifest: String): List<Pair<String, String>> =
            component.findAll(manifest).map { it.groupValues[1] to it.groupValues[2] }.toList()
    }

    /** Our own skip stand-in is neither: it is what SKIP becomes. */
    private val exempt = setOf("SkippedForNewerDataWorker")

    private val manifest: String get() = File(GuardKit.moduleDir, "src/main/AndroidManifest.xml").readText()

    @Test
    fun everyWorkerIsClassifiedExactlyOnce() {
        val found = GuardKit.mainSources().flatMap { (_, src) -> Scanner.workers(src) }.toSet() - exempt
        val both = NewerDataSkips.RUN intersect NewerDataSkips.SKIP
        assertTrue("classified as both RUN and SKIP: $both", both.isEmpty())
        val unclassified = found - NewerDataSkips.RUN - NewerDataSkips.SKIP
        assertTrue(
            "workers with no newer-data class (decide: SKIP if it reads or writes a database, RUN if it publishes recordings or never " +
                "touches one): $unclassified",
            unclassified.isEmpty(),
        )
        val stale = (NewerDataSkips.RUN + NewerDataSkips.SKIP) - found
        assertTrue("classified names with no worker class in main (renamed or removed?): $stale", stale.isEmpty())
    }

    /**
     * The `:restart` hand-over (G17-C r4) draws nothing and must touch no database, so it must NOT read the gate (reading it opens
     * one). The exemption holds only while the source stays that way: no setContent, no database, preferences or Room.
     */
    private val noUiNoDatabase = setOf(".data.RestartActivity")

    /**
     * G13-B (N2-027): the API 30 unlock step draws nothing and opens no database; it asks the system for the unlock and sends one
     * intent to a service. It runs in the app's own process, so it may log (the :restart process may not), and its source must stay
     * free of every UI and database word below. The exemption holds only while it does. G17-A1 adds the update confirm trampoline: it draws
     * nothing and keeps no state or storage of its own (the work is in UpdateConfirmFlow), and the same scan holds its source to that.
     */
    private val noUiMainProcess = setOf(".services.recording.UnlockThenActActivity", ".system.updates.UpdateConfirmActivity")

    @Test
    fun theExemptActivitiesDrawNothingAndTouchNoDatabase() {
        val forbidden = Regex("""setContent|setContentView|NewerDataGate|SharedPreferences|getSharedPreferences|Room|Database|AppLogger|ProcessScope|WorkManager|RestoreRestart|DataRestore|SchemaGuard""")
        val files = File(GuardKit.mainRoot, "").walkTopDown().filter { it.isFile && it.extension == "kt" }.associateBy { it.nameWithoutExtension }
        val mainFiles = files.keys
        noUiNoDatabase.forEach { name ->
            val own = name.substringAfterLast('.')
            // The activity and every class of ours it references (the closure), each one free of UI and database use.
            val seen = linkedSetOf(own)
            val queue = ArrayDeque(listOf(own))
            while (queue.isNotEmpty()) {
                val cls = queue.removeFirst()
                val code = GuardKit.clean((files[cls] ?: error("no source named $cls.kt; seen $seen")).readText()).masked
                assertTrue("$cls (reached from $name): ${forbidden.find(code)?.value}", forbidden.find(code) == null)
                mainFiles.filter { it != cls && Regex("""\b$it\b""").containsMatchIn(code) && seen.add(it) }.forEach { queue.add(it) }
            }
            assertEquals("the classes the :restart process may load", setOf("RestartActivity", "RestartHandoff"), seen)
        }
        assertTrue(noUiNoDatabase.all { it in Scanner.components(manifest).map { c -> c.second } })
    }

    @Test
    fun theUnlockStepDrawsNothingAndTouchesNoDatabase() {
        val forbidden = Regex("""setContent|setContentView|NewerDataGate|SharedPreferences|getSharedPreferences|Room|Database|ProcessScope|WorkManager|RestoreRestart|DataRestore|SchemaGuard|AppPreferences""")
        noUiMainProcess.forEach { name ->
            val file = File(GuardKit.mainRoot, name.removePrefix(".").replace('.', '/') + ".kt")
            assertTrue("$name has no source", file.isFile)
            val code = GuardKit.clean(file.readText()).masked
            assertTrue("$name: ${forbidden.find(code)?.value}", forbidden.find(code) == null)
        }
        assertTrue(noUiMainProcess.all { it in Scanner.components(manifest).map { c -> c.second } })
    }

    @Test
    fun everyActivityReadsTheStartScreenGate() {
        val all = Scanner.components(manifest).filter { it.first == "activity" }.map { it.second }
        assertTrue(all.isNotEmpty())
        val activities = all - noUiNoDatabase - noUiMainProcess
        val ungated = activities.filterNot { name ->
            val file = File(GuardKit.mainRoot, name.removePrefix(".").replace('.', '/') + ".kt")
            file.isFile && readsTheGateBeforeDrawing(GuardKit.clean(file.readText()).masked)
        }
        assertTrue("activities that draw before reading NewerDataGate (a newer database would crash them): $ungated", ungated.isEmpty())
    }

    /**
     * r2 L4: the gate is READ (a call, not a mention) inside onCreate before its first `setContent`, either directly or through a
     * function of the same class whose body calls `NewerDataGate.read(`.
     */
    private fun readsTheGateBeforeDrawing(code: String): Boolean {
        val onCreate = Regex("""override\s+fun\s+onCreate\s*\(""").find(code) ?: return false
        val body = braceBody(code, code.indexOf('{', onCreate.range.last)) ?: return false
        val draw = body.indexOf("setContent").takeIf { it >= 0 } ?: return false
        val readers = Regex("""fun\s+(\w+)\s*\([^)]*\)\s*\{""").findAll(code)
            .filter { m -> braceBody(code, m.range.last)?.contains("NewerDataGate.read(") == true }
            .map { it.groupValues[1] }.toList()
        val firstRead = (listOf("NewerDataGate.read(") + readers.map { "$it()" }).mapNotNull { call -> body.indexOf(call).takeIf { it >= 0 } }.minOrNull()
        return firstRead != null && firstRead < draw
    }

    private fun braceBody(code: String, open: Int): String? {
        if (open < 0 || code[open] != '{') return null
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return code.substring(open, i + 1) } }
        }
        return null
    }

    @Test
    fun theGateCheckTripsWhenTheReadComesAfterTheDrawOrIsOnlyMentioned() {
        val late = "class A { override fun onCreate(b: Bundle?) { setContent { } ; readGate() }\n fun readGate() { scope.launch { s = NewerDataGate.read(this) } } }"
        val mention = "class B { /* NewerDataGate.read( */ override fun onCreate(b: Bundle?) { val x = NewerDataGate.State.Usable; setContent { } } }"
        val good = "class C { private fun readGate() { scope.launch { s = NewerDataGate.read(this) } }\n override fun onCreate(b: Bundle?) { readGate(); setContent { } } }"
        assertTrue(!readsTheGateBeforeDrawing(GuardKit.clean(late).masked))
        assertTrue(!readsTheGateBeforeDrawing(GuardKit.clean(mention).masked))
        assertTrue(readsTheGateBeforeDrawing(GuardKit.clean(good).masked))
    }

    @Test
    fun everyOtherComponentIsClassified() {
        val rows = File(GuardKit.moduleDir, "src/test/resources/guard-sites/NewerDataComponents.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
        rows.forEach { assertTrue("a row needs: component, class, reason: $it", it.size >= 3 && it[1] in setOf("NO_DB", "CONTAINED") && it[2].isNotBlank()) }
        val classified = rows.map { it[0] }.toSet()
        val components = Scanner.components(manifest).filter { it.first != "activity" }.map { it.second }
        val unclassified = components.filterNot { it in classified }
        assertTrue("components with no newer-data row in NewerDataComponents.tsv: $unclassified", unclassified.isEmpty())
        val stale = classified - components.toSet()
        assertTrue("rows for components not in the manifest: $stale", stale.isEmpty())
    }

    @Test
    fun theFactoryIsWhatWorkManagerUses() {
        val app = GuardKit.clean(File(GuardKit.mainRoot, "CallVaultApplication.kt").readText()).masked
        assertTrue("CallVaultApplication must be the WorkManager Configuration.Provider", app.contains("Configuration.Provider"))
        assertTrue("its configuration must install NewerDataWorkerFactory", Regex("""setWorkerFactory\(\s*(?:[\w.]+\.)?NewerDataWorkerFactory\s*\)""").containsMatchIn(app))
        assertTrue(
            "the default WorkManager initializer must be removed, or the factory is never used",
            Regex("""androidx\.work\.WorkManagerInitializer"[^>]*tools:node="remove"""").containsMatchIn(manifest),
        )
    }

    @Test
    fun theScannersTripOnTheirSamples() {
        val sample = """
            class A(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) { }
            class B(
                c: Context,
                p: WorkerParameters,
            ) : Worker(c, p) { }
            object Holder { class C(c: Context, p: WorkerParameters) : ListenableWorker(c, p) { } }
            class NotOne(val worker: Worker) { }
            // class D(c: Context, p: WorkerParameters) : CoroutineWorker(c, p)
        """.trimIndent()
        assertEquals(listOf("A", "B", "C"), Scanner.workers(sample))
        val xml = """<activity android:name=".X" /><receiver
            android:exported="false"
            android:name=".r.Y" /><service android:name=".s.Z" />"""
        assertEquals(listOf("activity" to ".X", "receiver" to ".r.Y", "service" to ".s.Z"), Scanner.components(xml))
    }
}
