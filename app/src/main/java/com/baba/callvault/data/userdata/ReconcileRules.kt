/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.userdata

import com.baba.callvault.data.transcripts.db.RecordingUserSyncEntry

/**
 * The database against the sidecar, for one recording (BabApps #431). Pure: no IO.
 *
 * 1. A ledger row with an UNSTAR INTENT (the user's own in-app unstar, not yet in every sidecar) means the DB wins and the
 *    sidecar is rewritten: a pending unstar is not undone. A merely dirty row (a tag change, say) is not enough: only an
 *    explicit unstar may clear a star, so a sidecar's star is adopted even when the row is dirty.
 * 2. No DB knowledge of the name (reinstall, new phone, a renamed file) means the sidecar wins: its star and tags are adopted.
 * 3. Both present, ledger clean, and they disagree: whichever side says starred wins (the only way to clear a star is an
 *    in-app unstar, which writes both sides under rule 1); tags are the union; whichever side lacks something is rewritten.
 *    A block this install wrote itself (its origin) is never adopted: the database is newer by definition (round 3, N2).
 * 4. A `content_key` that does not match the file's: that sidecar describes other bytes and is ignored for this name.
 *
 * A missing user block, or a sidecar that could not be read, never means "unstarred".
 */
object ReconcileRules {

    /** What the database holds for the name. [known] is false when it has no ledger row and no star or tag. */
    data class Db(val starred: Boolean, val tags: Set<String>, val ledger: RecordingUserSyncEntry?) {
        /** A queue row (rev 0) holds no knowledge: it only says the sidecar has not been compared yet. */
        val known: Boolean get() = (ledger != null && ledger.rev > 0) || starred || tags.isNotEmpty()
    }

    data class Decision(
        /** Put the star on in the database. */
        val adoptStar: Boolean = false,
        /** Tags to add in the database. */
        val adoptTags: Set<String> = emptySet(),
        /** The sidecar should be (re)written from the database state. */
        val rewriteSidecar: Boolean = false,
        /** The ledger should take the sidecar's revision and be clean (only when something was adopted and nothing needs writing). */
        val adoptedRev: Long? = null,
        /** The sidecar describes other bytes: leave it alone for this name. */
        val ignored: Boolean = false,
    ) {
        val isNoop: Boolean get() = !adoptStar && adoptTags.isEmpty() && !rewriteSidecar && !ignored
    }

    /** @param fileKey the content key of the file under this name, when known (its fingerprint), else null. */
    fun decide(read: UserRead, db: Db, fileKey: String?, ownOrigin: String? = null): Decision {
        val ledger = db.ledger
        if (ledger != null && ledger.isDirty && ledger.unstarIntent) return Decision(rewriteSidecar = true)
        val dirty = ledger?.isDirty == true
        return when (read) {
            is UserRead.Unreadable -> if (db.known) Decision(rewriteSidecar = true) else Decision()
            UserRead.NoInfo -> if (db.known && (db.starred || db.tags.isNotEmpty() || ledger != null)) Decision(rewriteSidecar = true) else Decision()
            is UserRead.Present -> decidePresent(read.block, db, fileKey, ownOrigin).let { if (dirty && !it.ignored) it.copy(rewriteSidecar = true) else it }
        }
    }

    private fun decidePresent(block: UserBlock, db: Db, fileKey: String?, ownOrigin: String?): Decision {
        if (block.contentKey != null && fileKey != null && block.contentKey != fileKey) return Decision(ignored = true)
        // A block this install wrote says what the database said then; the database knows better now (a tag removed while a
        // folder could not be written must not come back). It is rewritten when it differs.
        if (db.known && ownOrigin != null && block.origin == ownOrigin) {
            // Only an explicit unstar clears a star (rule 1), and a block of ours older than the user's last unstar is stale (round 4, L3).
            val adoptStar = block.starred && !db.starred && block.rev > (db.ledger?.unstarredRev ?: 0L)
            val differs = adoptStar || block.starred != db.starred || block.tags.toSet() != db.tags
            return if (differs) Decision(adoptStar = adoptStar, rewriteSidecar = true) else Decision()
        }
        if (!db.known) {
            if (block.isEmpty) return Decision()
            return Decision(adoptStar = block.starred, adoptTags = block.tags.toSet(), adoptedRev = block.rev)
        }
        val adoptStar = block.starred && !db.starred
        val adoptTags = block.tags.toSet() - db.tags
        val rewrite = (db.starred && !block.starred) || (db.tags - block.tags.toSet()).isNotEmpty() || adoptStar || adoptTags.isNotEmpty()
        return Decision(adoptStar = adoptStar, adoptTags = adoptTags, rewriteSidecar = rewrite)
    }
}
