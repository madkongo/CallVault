/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class CollectionLines(override val text: String) : LogTemplate {
    COLLECTION_ADD("collection add: {} added, {} already there, {} skipped (deleted meanwhile)"),
    COLLECTION_ADD_FAILED("collection add failed ({}); nothing was changed"),
    COLLECTION_ADD_REFUSED("collection add refused: the name is Starred's own"),
    COLLECTION_REMOVE("collection remove: {} call(s) left the collection"),
    COLLECTION_EDIT_FAILED("collection edit failed: {} ({}); nothing was changed"),
    LIBRARY_DELETE_REFUSED_SECTION("library delete refused: the selection belongs to no text page; nothing deleted"),
    ;
    override val area get() = "COLLECTION"
}
