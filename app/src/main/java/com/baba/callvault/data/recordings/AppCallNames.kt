/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.DurablePrefs
import com.baba.callvault.utils.RecordingFileNameFormatter
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.RecordingFileNameFormatter.FileNamePlaceholder
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.RecordingName
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AppCallNameLines
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

/**
 * The app-call marks (BabApps #560): which file names CallVault published as an app call under the custom template, with the app's
 * label and the template used. A template name is never read as an app call on its own evidence (a contact named "WhatsApp" must
 * stay a phone call), so the mark is the proof. Device-local: settings export copies only AppPreferences' own keys.
 *
 * Kept for good (an unmerge or a trash restore brings the same names back). The in-memory copy is an immutable snapshot swapped
 * under [lock]; the lock is never held across a disk write. The lasting writes are [commitMark] (the call end, before the publish),
 * [keepForWaiting] (the waiting save) and [copy].
 */
@DurablePrefs(offMain = "commitMark: AppCallPublishName.atCallEnd, on the app call's finish thread just before its SAF publish; copy: TranscriptRekey.rename and MergeService.publish, both suspend on IO; keepForWaiting: WaitingPublisher.save, a worker")
object AppCallNames {

    private const val FILE = "cv_app_call_names"

    /** Each template under its own key, so two writes can never shorten the list; '/' never occurs in a file name. */
    private const val TEMPLATE_KEY = "/template/"

    private const val VALUE_SEP = '|'

    /** A provider's clash number and G02-E's repaired copy keep the name they were given, as in [AuthoredName]. */
    private val NUMBERED = Regex(""" \(\d{1,3}\)$""")
    private const val REPAIRED = " (repaired)"

    /** The known app labels a markless name may carry (D3b), compared case-sensitively. Phone and Dialer are phone calls. */
    private val KNOWN_APP_LABELS = RecordingName.KNOWN_CALLING_APP_LABELS - setOf(RecordingFileNameFormatter.PHONE_SOURCE, "Dialer")

    data class Mark(val label: String, val template: String)

    /** [templates] by index; an index whose template never reached disk is null (its marks are skipped, the rest kept: review M1). */
    private class Store(val marks: Map<String, Mark>, val templates: List<String?>, val writable: Boolean) {
        val labels: Set<String> by lazy { marks.values.mapTo(HashSet()) { it.label } }
    }

    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var store: Store? = null
    private val commitFailLogged = AtomicBoolean(false)
    private val templateFailLogged = AtomicBoolean(false)
    private val rebuildNoneLogged = AtomicBoolean(false)
    /** Compiled templates by text (a ConcurrentHashMap holds no null, so a template that cannot compile is kept as an empty box). */
    private class Compiled(val pattern: AuthoredName.Capturing?)
    private val patterns = ConcurrentHashMap<String, Compiled>()

    /** Test seam (review L7): the one disk write, with the mark's key. True when the editor committed. */
    @VisibleForTesting
    internal var commitEditor: (String, SharedPreferences.Editor) -> Boolean = { _, editor -> editor.commit() }

    /** Once, from Application.onCreate (main process): the marks load off the main thread (review L6). */
    fun install(context: Context) {
        appContext = context.applicationContext
        val app = context.applicationContext
        ProcessScope.scope.launch {
            runCatchingSuspend { current() }.onFailure { e -> CallEndLog.record(app, SafeLine.of(AppCallNameLines.AN_MARKS_UNREADABLE, Arg.cls(e))) }
        }
    }

    /** The mark of [displayName] (its clash number or "(repaired)" ignored), or null. */
    fun markOf(displayName: String): Mark? = current().marks[keyOf(displayName)]

    /** Records the mark of a call published as [displayName], in memory only (S3); [commitMark] makes it last. */
    fun record(displayName: String, label: String, template: String) {
        synchronized(lock) {
            val s = loaded()
            val templates = if (template in s.templates) s.templates else s.templates + template
            store = Store(s.marks + (keyOf(displayName) to Mark(label, template)), templates, s.writable)
        }
    }

    /** Writes [displayName]'s mark to disk with commit(), off the main thread (S5). Nothing when it has none. */
    fun commitMark(displayName: String) {
        val s = current()
        val key = keyOf(displayName)
        val mark = s.marks[key] ?: return
        write(s, key, mark)
    }

    /** [from]'s mark copied to [to] and kept (D10, D13). [to]'s own mark, if any, stays; [from]'s stays too (D5a). */
    fun copy(from: String, to: String) {
        val key = keyOf(to)
        val (s, mark) = synchronized(lock) {
            val s = loaded()
            val mark = s.marks[keyOf(from)] ?: return
            if (s.marks.containsKey(key)) return
            val next = Store(s.marks + (key to mark), s.templates, s.writable)
            store = next
            next to mark
        }
        write(s, key, mark)
    }

    /** [NONE] the first time in a process (one line), [NONE_AGAIN] after (no line: review L4). */
    enum class Kept { NOT_APP_CALL, KEPT, REBUILT, NONE, NONE_AGAIN }

    /**
     * A waiting app call about to be saved as [displayName] (S8, D14): its mark kept on disk, or rebuilt from the templates used for
     * app calls (newest first) and the active one when it was lost. [isAppCall] is the note's `voip=true`, which already proves the
     * kind; the template only gives the label. An older `_voip` name reads by its token and gets none.
     */
    fun keepForWaiting(displayName: String, isAppCall: Boolean): Kept {
        if (!isAppCall) return Kept.NOT_APP_CALL
        if (markOf(displayName) != null) {
            commitMark(displayName)
            return Kept.KEPT
        }
        if (RecordingsRepository.hasVoipToken(displayName)) return none()
        val candidates = (current().templates.filterNotNull().asReversed() + listOfNotNull(activeTemplate())).distinct()
        for (template in candidates) {
            val label = sourceOf(displayName, template) ?: continue
            record(displayName, label, template)
            commitMark(displayName)
            return Kept.REBUILT
        }
        return none()
    }

    private fun none(): Kept = if (rebuildNoneLogged.compareAndSet(false, true)) Kept.NONE else Kept.NONE_AGAIN

    /**
     * D3b: a name with no mark and no `_voip` token that may still be an app call (its mark lost). It is shown as a phone call, but
     * nothing is learned or stored from it (call family, call-log length). Review H1: when it fits a `{source}` template known here
     * (the active one, or one used for app calls), its source slot decides: `Phone` is a phone call; any other word that is not a
     * direction or a number may be an app. A name that fits none of them is read by its words: a whole `Phone` token is a phone
     * call; a known app label, a label of a marked call, or the generic "App call" may be an app.
     */
    fun looksLikeAppCall(displayName: String): Boolean {
        if (markOf(displayName) != null || RecordingsRepository.hasVoipToken(displayName)) return false
        if (ImportedRecording.isImported(displayName)) return false
        slotUnderKnownTemplate(displayName)?.let { slot -> return !slot.equals(RecordingFileNameFormatter.PHONE_SOURCE, ignoreCase = true) }
        val tokens = normalizedBase(displayName).split('_')
        if (tokens.any { it == RecordingFileNameFormatter.PHONE_SOURCE }) return false
        val labels = current().labels
        return tokens.any { it in KNOWN_APP_LABELS || it in labels || it == GENERIC_APP_LABEL }
    }

    /** The first source slot [displayName] fills under a known `{source}` template that can name a source (not blank, a direction, a number). */
    private fun slotUnderKnownTemplate(displayName: String): String? {
        val base = normalizedBase(displayName)
        val templates = (listOfNotNull(activeTemplate()) + current().templates.filterNotNull().asReversed()).distinct()
            .filter { FileNamePlaceholder.SOURCE.tag in it && FileNamePlaceholder.DATE.tag in it }
        for (template in templates) {
            for (pattern in listOfNotNull(appCallPattern(template), phonePattern(template))) {
                val slot = pattern.regex.matchEntire(base)?.let { pattern.groupOf(it, FileNamePlaceholder.SOURCE.tag)?.value } ?: continue
                if (slot.isBlank() || slot == "in" || slot == "out" || RecordingsRepository.looksLikePhoneNumber(slot)) continue
                return slot
            }
        }
        return null
    }

    private fun phonePattern(template: String): AuthoredName.Capturing? = compiled("phone:$template") { compileOrNull(template, false) }

    /** A marked name read with its own template (D3, mark first); null when [displayName] has no mark. */
    internal fun parse(displayName: String): RecordingsRepository.ParsedName? {
        val mark = markOf(displayName) ?: return null
        val base = normalizedBase(displayName)
        val pattern = appCallPattern(mark.template)
        val match = pattern?.regex?.matchEntire(base)
        if (pattern == null || match == null) {
            // Renamed outside the template's shape: the app and the date, nothing guessed.
            val raw = RecordingsRepository.DATE_TOKEN.find(base)?.value
            return RecordingsRepository.ParsedName(null, raw?.let(RecordingsRepository::formatDate), raw?.let(RecordingsRepository::parseStartedAt), null, null, mark.label)
        }
        val raw = pattern.groupOf(match, FileNamePlaceholder.DATE.tag)?.value.orEmpty()
        val direction = when (pattern.groupOf(match, FileNamePlaceholder.DIRECTION.tag)?.value) {
            "in" -> RecordingDirection.INCOMING
            "out" -> RecordingDirection.OUTGOING
            else -> null
        }
        return RecordingsRepository.ParsedName(
            direction = direction,
            displayDate = RecordingsRepository.formatDate(raw),
            startedAtMillis = RecordingsRepository.parseStartedAt(raw),
            number = null,
            contactName = pattern.groupOf(match, FileNamePlaceholder.CONTACT_NAME.tag)?.value?.ifBlank { null },
            voipApp = mark.label,
        )
    }

    /** [base] (no extension) matched against the ACTIVE template: the source slot's range, or null when it does not match or has none (D4). */
    internal fun activeSourceSlot(base: String): IntRange? {
        val template = activeTemplate() ?: return null
        if (FileNamePlaceholder.SOURCE.tag !in template) return null
        val pattern = phonePattern(template) ?: return null
        val match = pattern.regex.matchEntire(base) ?: return null
        return pattern.groupOf(match, FileNamePlaceholder.SOURCE.tag)?.range
    }

    /** True when the active template has no `{source}` and fits [base] whole: a `Phone` there is a contact's own word (D4). */
    internal fun activeTemplateFitsWithoutSource(base: String): Boolean {
        val template = activeTemplate() ?: return false
        if (FileNamePlaceholder.SOURCE.tag in template) return false
        val pattern = phonePattern(template) ?: return false
        return pattern.regex.matches(base)
    }

    /** The source slot's text in [displayName] under [template], when it can name an app (not blank, not Phone). */
    private fun sourceOf(displayName: String, template: String): String? {
        if (FileNamePlaceholder.SOURCE.tag !in template || FileNamePlaceholder.DATE.tag !in template) return null
        val pattern = appCallPattern(template) ?: return null
        val match = pattern.regex.matchEntire(normalizedBase(displayName)) ?: return null
        return pattern.groupOf(match, FileNamePlaceholder.SOURCE.tag)?.value
            ?.takeUnless { it.isBlank() || it.equals(RecordingFileNameFormatter.PHONE_SOURCE, ignoreCase = true) }
    }

    /** [template] as an app call fills it: no number and no cross-country fact, so both are gone with one separator (D7). */
    private fun appCallPattern(template: String): AuthoredName.Capturing? = compiled("app:$template") {
        compileOrNull(
            RecordingFileNameFormatter.dropEmptyTags(template, setOf(FileNamePlaceholder.PHONE_NUMBER.tag, FileNamePlaceholder.CROSS_COUNTRY.tag)),
            true,
        )
    }

    private fun compiled(key: String, make: () -> AuthoredName.Capturing?): AuthoredName.Capturing? {
        patterns[key]?.let { return it.pattern }
        if (patterns.size > MAX_PATTERNS) patterns.clear()
        return Compiled(make()).also { patterns[key] = it }.pattern
    }

    private fun compileOrNull(template: String, appCall: Boolean): AuthoredName.Capturing? = runCatching {
        val capture = setOf(FileNamePlaceholder.DATE.tag, FileNamePlaceholder.DIRECTION.tag, FileNamePlaceholder.SOURCE.tag, FileNamePlaceholder.CONTACT_NAME.tag)
        AuthoredName.compileCapturing(template, if (appCall) capture else setOf(FileNamePlaceholder.SOURCE.tag))
    }.onFailure(::templateFailed).getOrNull()

    private const val MAX_PATTERNS = 32

    /** A template index past this is not one this code wrote (one per template the user ever used for app calls). */
    private const val MAX_TEMPLATES = 10_000

    /** The label an app call gets when the recorder never said which app it was (VoipIdentityJob.GENERIC_LABEL). */
    private const val GENERIC_APP_LABEL = com.baba.callvault.services.recording.VoipIdentityJob.GENERIC_LABEL

    private fun activeTemplate(): String? =
        appContext?.let { runCatching { AppPreferences(it).getFileNameTemplate() }.onFailure(::templateFailed).getOrNull() }

    /** A template that cannot be read or compiled: one always-on line per process (a name under it reads as the app and date only). */
    private fun templateFailed(e: Throwable) {
        val context = appContext ?: return
        if (templateFailLogged.compareAndSet(false, true)) CallEndLog.record(context, SafeLine.of(AppCallNameLines.AN_TEMPLATE_UNREADABLE, Arg.cls(e)))
    }

    /** The name with its clash number and "(repaired)" removed, extension kept: the key a mark is stored under. */
    internal fun keyOf(displayName: String): String {
        val dot = displayName.lastIndexOf('.')
        val extension = if (dot > 0) displayName.substring(dot) else ""
        return normalizedBase(displayName) + extension
    }

    private fun normalizedBase(displayName: String): String {
        val dot = displayName.lastIndexOf('.')
        val base = if (dot > 0) displayName.substring(0, dot) else displayName
        return base.replace(NUMBERED, "").removeSuffix(REPAIRED).replace(NUMBERED, "")
    }

    private fun current(): Store = store ?: synchronized(lock) { loaded() }

    /** Under [lock]: the snapshot, loading it first. Not installed (a JVM test, the `:drive` process): empty, and never written. */
    private fun loaded(): Store {
        store?.let { return it }
        val context = appContext ?: return Store(emptyMap(), emptyList(), writable = false).also { store = it }
        return load(context).also { store = it }
    }

    private fun load(context: Context): Store {
        val all = try {
            prefs(context).all
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(AppCallNameLines.AN_MARKS_UNREADABLE, Arg.cls(e)))
            return Store(emptyMap(), emptyList(), writable = false)
        }
        val byIndex = all.keys.filter { it.startsWith(TEMPLATE_KEY) }
            .mapNotNull { k -> k.removePrefix(TEMPLATE_KEY).toIntOrNull()?.takeIf { it in 0 until MAX_TEMPLATES }?.let { i -> (all[k] as? String)?.let { i to it } } }
            .toMap()
        val list = List((byIndex.keys.maxOrNull() ?: -1) + 1) { byIndex[it] }
        var corrupt = 0
        val marks = HashMap<String, Mark>()
        for ((key, value) in all) {
            if (key.startsWith(TEMPLATE_KEY)) continue
            val text = value as? String
            val index = text?.substringBefore(VALUE_SEP, "")?.toIntOrNull()
            val label = text?.substringAfter(VALUE_SEP, "").orEmpty()
            val template = index?.let { list.getOrNull(it) }
            if (template == null || label.isBlank()) { corrupt++; continue }
            marks[key] = Mark(label, template)
        }
        if (corrupt > 0) CallEndLog.record(context, SafeLine.of(AppCallNameLines.AN_MARK_CORRUPT, Arg.count(corrupt)))
        return Store(marks, list, writable = true)
    }

    private fun write(s: Store, key: String, mark: Mark) {
        val context = appContext ?: return
        if (!s.writable) return
        val index = s.templates.indexOf(mark.template).takeIf { it >= 0 } ?: return
        val failure: Throwable? = try {
            // Every template up to this one, so a template whose own first mark never reached disk leaves no gap (review M1).
            val editor = prefs(context).edit()
            for (i in 0..index) s.templates[i]?.let { editor.putString(TEMPLATE_KEY + i, it) }
            editor.putString(key, "$index$VALUE_SEP${mark.label}")
            if (commitEditor(key, editor)) null else java.io.IOException("commit returned false")
        } catch (e: Exception) {
            e
        }
        if (failure != null && commitFailLogged.compareAndSet(false, true)) {
            CallEndLog.record(context, SafeLine.of(AppCallNameLines.AN_MARK_COMMIT_FAILED, Arg.cls(failure)))
        }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** A process restart, for tests: the in-memory snapshot dropped, the context kept (or replaced). */
    @VisibleForTesting
    internal fun resetForTest(context: Context?) {
        synchronized(lock) {
            appContext = context?.applicationContext
            store = null
            patterns.clear()
            commitFailLogged.set(false)
            templateFailLogged.set(false)
            rebuildNoneLogged.set(false)
            commitEditor = { _, editor -> editor.commit() }
        }
    }
}
