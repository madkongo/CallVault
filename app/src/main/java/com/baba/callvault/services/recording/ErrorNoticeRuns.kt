/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.utils.DurablePrefs

/**
 * The saved run of each route's folded not-recorded notice (W3-G12 §4.1, #374): what the last post said, so the next call's notice can
 * be silent, loud, or a reminder. A decision is made under one lock on an immutable [RouteRun] and committed on the `cv-state` queue of
 * the always-on writer, never dropped and never on a caller's thread. The state is read once (the app-start warm-up calls [warm] off
 * the main thread); a read that fails or finds damaged text is a LOST state, which alerts and starts a new run (Q1: unknown never
 * means "already told").
 */
@DurablePrefs(offMain = "every commit runs on the cv-state queue of the always-on writer, never on a caller's thread; the loads are plain reads")
object ErrorNoticeRuns {

    private const val FILE = "cv_error_notice"

    private val lock = Any()
    private val loaded = HashMap<NoticeRoute, Slot>()

    /** A route's state once read: [run] null with [lost] false is "no run yet" (nothing saved), with [lost] true it was unreadable. */
    internal class Slot(val run: RouteRun?, val lost: Boolean)

    /** Reads every route's saved run if nothing is loaded yet. It never overwrites a mark set first (a swipe on a cold start). */
    fun warm(context: Context) = synchronized(lock) {
        NoticeRoute.entries.filter { it != NoticeRoute.NONE }.forEach { ensureLoaded(context, it) }
    }

    private fun ensureLoaded(context: Context, route: NoticeRoute): Slot = loaded.getOrPut(route) { read(context, route) }

    private fun read(context: Context, route: NoticeRoute): Slot = try {
        val text = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(route.name, null)
        val run = NoticeFold.decode(text)
        Slot(run, lost = text != null && run == null)
    } catch (_: Exception) {
        Slot(null, lost = true)
    }

    /** The verdict for one post and the run it replaced, so a post that did not reach the phone can be taken back ([rollback]). */
    internal class Posted(val decision: FoldDecision, val before: Slot)

    /** Decides the post of [cause] on [route] for the call [callKey] and saves the new run. Never throws. */
    internal fun post(context: Context, route: NoticeRoute, cause: NoticeCause, callKey: Long?, now: Long): Posted = synchronized(lock) {
        val slot = ensureLoaded(context, route)
        val decision = NoticeFold.decide(slot.run, slot.lost, cause, callKey, now)
        commit(context, route, decision.next)
        Posted(decision, slot)
    }

    /**
     * The notice was not handed to the phone (the system refused it): the run goes back to what it was, so a failed post never counts as
     * "told" (checklist Q1: a mark is set only after the work succeeded). Nothing is undone if a later post has already changed the run.
     */
    internal fun rollback(context: Context, route: NoticeRoute, posted: Posted) = synchronized(lock) {
        if (loaded[route]?.run != posted.decision.next) return@synchronized
        loaded[route] = posted.before
        persist(context, route, posted.before.run?.let { NoticeFold.encode(it) })
    }

    /** The user swiped the route's notice away: the next failure alerts again. Loads the state first if it is not loaded yet. */
    fun markSwiped(context: Context, route: NoticeRoute) = synchronized(lock) {
        val slot = ensureLoaded(context, route)
        val run = slot.run ?: return@synchronized
        if (run.swiped) return@synchronized
        commit(context, route, run.copy(swiped = true))
    }

    /** The route's run, or null when there is none or it is lost. */
    fun current(context: Context, route: NoticeRoute): RouteRun? = synchronized(lock) { ensureLoaded(context, route).run }

    /** A good call ended the problem: forget the run so the next failure is a first one. */
    fun clear(context: Context, route: NoticeRoute) = synchronized(lock) {
        loaded[route] = Slot(null, lost = false)
        persist(context, route, null)
    }

    private fun commit(context: Context, route: NoticeRoute, run: RouteRun) {
        loaded[route] = Slot(run, lost = false)
        persist(context, route, NoticeFold.encode(run))
    }

    private fun persist(context: Context, route: NoticeRoute, text: String?) {
        val app = context.applicationContext
        AlwaysOnWriter.postState {
            val edit = app.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            if (text == null) edit.remove(route.name) else edit.putString(route.name, text)
            edit.commit()
        }
    }

    internal fun forgetForTest() = synchronized(lock) { loaded.clear() }
}
