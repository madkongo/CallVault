/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.content.Intent
import android.content.pm.ResolveInfo
import android.os.IBinder

/** What the log says about the package in front at a Wireless-debugging change (never the package). It decides nothing. */
enum class FocusWord { DEVSETTINGS, OTHER, UNKNOWN }

/** Why the in-process query gave no answer: a closed set for the log. */
enum class FocusWhy { MISSING_API, THREW, TIMEOUT, NULL_ANSWER }

/** [word], and for [FocusWord.UNKNOWN] the [why] and the [error] (only its class is ever said). */
class FocusReport(val word: FocusWord, val why: FocusWhy? = null, val error: Throwable? = null)

/**
 * Who answers the developer-settings intent, asked IN PROCESS by the recorder (BabApps #484 A2 round 2): one binder transaction
 * to the package manager it can already reach, no process spawn, once per Wireless-debugging CHANGE, AFTER the change record is written.
 * Its answer feeds ONLY the log word ([FocusReport]); the record's focus (the attribution input) is the old hash, whatever this does.
 */
internal object DevSettingsQuery {

    private const val MATCH_DEFAULT_ONLY = 0x00010000
    private const val USER_0 = 0
    private const val ACTION = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"

    /** What one lookup found. */
    sealed class Answer {
        class Packages(val names: Set<String>) : Answer()
        class Failed(val why: FocusWhy, val error: Throwable? = null) : Answer()
    }

    /** Never throws: a failure is an [Answer.Failed] with its closed reason. */
    fun lookup(): Answer = try {
        val names = query()
        if (names.isNullOrEmpty()) Answer.Failed(FocusWhy.NULL_ANSWER) else Answer.Packages(names)
    } catch (t: Throwable) {
        Answer.Failed(whyOf(t), t)
    }

    /** A missing or renamed hidden API (class, method, linkage) is MISSING_API; anything else it threw is THREW. */
    fun whyOf(t: Throwable): FocusWhy {
        val root = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        return if (root is ClassNotFoundException || root is NoSuchMethodException || root is NoSuchFieldException || root is LinkageError) FocusWhy.MISSING_API else FocusWhy.THREW
    }

    /** Null for a null binder, manager, answer or list (a null answer, not an error). */
    private fun query(): Set<String>? {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "package") as? IBinder ?: return null
        val manager = Class.forName("android.content.pm.IPackageManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return null
        // queryIntentActivities(Intent, String resolvedType, long flags, int userId) from Android 13, with int flags before it.
        val method = manager.javaClass.methods.firstOrNull { it.name == "queryIntentActivities" && it.parameterTypes.size == 4 }
            ?: throw NoSuchMethodException("queryIntentActivities")
        val flags: Any = if (method.parameterTypes[2] == Long::class.javaPrimitiveType) MATCH_DEFAULT_ONLY.toLong() else MATCH_DEFAULT_ONLY
        val slice = method.invoke(manager, Intent(ACTION), null, flags, USER_0) ?: return null
        val list = slice.javaClass.getMethod("getList").invoke(slice) as? List<*> ?: return null
        return list.mapNotNull { (it as? ResolveInfo)?.activityInfo?.packageName }.toSet()
    }
}

/** The record's focus token and the log word for the package in front at a change. */
internal object WdFocusToken {
    /** The record's focus for [frontPackage]: ALWAYS the hash, exactly as before A2. The query is not an input: a failed one cannot change a decision. */
    fun of(frontPackage: String): String = WdWatchRecord.focusPackage(frontPackage)

    /** The log word: devsettings or other when the query answered, unknown (with its reason) when it did not. */
    fun report(frontPackage: String, answer: DevSettingsQuery.Answer?): FocusReport = when (answer) {
        is DevSettingsQuery.Answer.Packages ->
            FocusReport(if (frontPackage in answer.names) FocusWord.DEVSETTINGS else FocusWord.OTHER)
        is DevSettingsQuery.Answer.Failed -> FocusReport(FocusWord.UNKNOWN, answer.why, answer.error)
        null -> FocusReport(FocusWord.UNKNOWN, FocusWhy.TIMEOUT)
    }
}
