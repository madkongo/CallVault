/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.ui.common.ContactEntry
import com.baba.callvault.ui.common.PickerBulk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Whether the contact-filter rule applies to incoming or outgoing calls.
 * Used when opening the contact picker so the app knows which list to update.
 */
enum class ContactPickerType {
    INCOMING,
    OUTGOING
}

/**
 * All the data needed to display the [ContactSelectionDialog].
 *
 * [ContactPickerViewModel.contactPickerState] is null when the dialog is closed and non-null
 * when it should be shown. [SettingsScreen] checks this value and opens the dialog automatically.
 *
 * @param type            Whether the picker is for incoming or outgoing calls.
 * @param contacts        The list of contacts loaded from the device.
 * @param selectedNumbers Phone numbers already on the list being edited (shown pre-checked).
 * @param recordOnly      True when the list being edited is the "record only these" list
 *                        ([AppPreferences.IgnoreContactsMode.ONLY_SELECTED]) rather than the skip list.
 */
data class ContactPickerState(
    val type: ContactPickerType,
    val contacts: List<ContactEntry>,
    val selectedNumbers: Set<String>,
    val recordOnly: Boolean = false,
    /** The ticks and the search being made, seeded once per open (G11-A, N2-139). */
    val edits: ContactPickerEdits = ContactPickerEdits(selectedNumbers),
)

/**
 * What the user is ticking and typing in the open picker (G11-A, N2-139). Held by [ContactPickerViewModel], which survives a
 * rotation, so the ticks and the search do too; not the saved-state Bundle, because "Select all" over 3,000 contacts would
 * be about 90 KB there. A new one is made each time the picker opens (seeded from the saved list), so a reopened picker
 * never shows an abandoned edit. Stated limit (L8): a process death while it is open drops the ticks made since it opened;
 * the saved selection is untouched.
 */
class ContactPickerEdits(initial: Set<String>) {
    /** Per-item granularity: toggling one row recomposes that row only. */
    val ticks: SnapshotStateList<String> = mutableStateListOf<String>().apply { addAll(initial) }
    var query: String by mutableStateOf("")

    /**
     * The "Select all" / "Unselect all" tap (N2-025): acts on the [shown] numbers only, so a search never changes a selection
     * the user cannot see ([PickerBulk]).
     */
    fun toggleShown(shown: List<String>) {
        val next = PickerBulk.toggle(ticks.toList(), shown)
        if (next == ticks.toList()) return
        ticks.clear()
        ticks.addAll(next)
    }
}

/**
 * The "Brain" of the contact-picker dialog.
 *
 * [contactPickerState] is null when the dialog is closed and non-null when it should be
 * shown. [SettingsScreen] observes this via `collectAsState()` — the "bridge" that watches
 * the `StateFlow` and triggers a refresh (recompose) whenever the dialog opens or closes.
 */
class ContactPickerViewModel(application: Application) : AndroidViewModel(application) {

    /**
     * Application context - safe to store in a ViewModel because it lives as long as the
     * app process, unlike an Activity context which is destroyed and recreated on every rotation.
     */
    private val appContext  = application.applicationContext

    /**
     * Read and Manager AppPreference settings
     */
    private val preferences = AppPreferences(appContext)

    private val _contactPickerState = MutableStateFlow<ContactPickerState?>(null)

    /**
     * The current state of the [ContactSelectionDialog] - the "Snapshot" driving the dialog UI.
     *
     * The UI uses `collectAsState()` to observe this flow; setting it to a non-null
     * [ContactPickerState] triggers a refresh (recompose) that opens the dialog, and setting
     * it back to `null` triggers a refresh (recompose) that closes it.
     */
    val contactPickerState: StateFlow<ContactPickerState?> = _contactPickerState.asStateFlow()

    /**
     * Opens the contact-picker dialog for either incoming or outgoing calls.
     *
     * Loads the device contacts list in the background (so the screen doesn't freeze),
     * then shows the [ContactSelectionDialog] with the contacts already pre-selected based
     * on the saved settings.
     *
     * @param type Whether the picker is for incoming or outgoing call filtering.
     */
    fun openContactPicker(type: ContactPickerType) {
        if (!PermissionChecks.hasContactsPermission(appContext)) return
        // The mode chosen for this direction decides which list the picker edits: each list mode keeps
        // its own, so switching modes never turns a skip list into a record list.
        val mode = when (type) {
            ContactPickerType.INCOMING -> preferences.getIgnoreContactsModeIncoming()
            ContactPickerType.OUTGOING -> preferences.getIgnoreContactsModeOutgoing()
        }
        val recordOnly = mode == AppPreferences.IgnoreContactsMode.ONLY_SELECTED
        // Run in the background so loading contacts doesn't freeze the screen.
        viewModelScope.launch {
            val contacts = loadContactsFromDevice()
            val selectedNumbers = when (type) {
                ContactPickerType.INCOMING ->
                    if (recordOnly) preferences.getRecordOnlyContactsIncoming() else preferences.getIgnoredContactsIncoming()
                ContactPickerType.OUTGOING ->
                    if (recordOnly) preferences.getRecordOnlyContactsOutgoing() else preferences.getIgnoredContactsOutgoing()
            }
            _contactPickerState.value = ContactPickerState(type, contacts, selectedNumbers, recordOnly)
        }
    }

    /**
     * Saves the contacts the user selected in the [ContactSelectionDialog] to the list it was opened for,
     * and closes the dialog. Call [SettingsViewModel.refresh] afterwards to update the settings screen.
     *
     * @param numbers The phone numbers the user selected.
     */
    fun confirmContactPicker(numbers: Set<String>) {
        val picker = _contactPickerState.value
        when {
            picker == null -> Unit // Dialog was closed before confirming; nothing to save.
            picker.type == ContactPickerType.INCOMING && picker.recordOnly -> preferences.setRecordOnlyContactsIncoming(numbers)
            picker.type == ContactPickerType.INCOMING -> preferences.setIgnoredContactsIncoming(numbers)
            picker.recordOnly -> preferences.setRecordOnlyContactsOutgoing(numbers)
            else -> preferences.setIgnoredContactsOutgoing(numbers)
        }
        _contactPickerState.value = null
    }

    /** Closes the [ContactSelectionDialog] without saving any changes. */
    fun dismissContactPicker() {
        _contactPickerState.value = null
    }

    /**
     * Loads all contacts from the device address book.
     * Runs in the background so it doesn't freeze the screen.
     *
     * @return A sorted list of [ContactEntry] objects, or an empty list if the Contacts
     *         permission is missing.
     */
    private suspend fun loadContactsFromDevice(): List<ContactEntry> {
        if (!PermissionChecks.hasContactsPermission(appContext)) return emptyList()
        // withContext(Dispatchers.IO) runs the database query in the background.
        return withContext(Dispatchers.IO) {
            val resolver = appContext.contentResolver
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
                android.provider.ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
            )
            val contacts    = mutableListOf<ContactEntry>()
            val seenNumbers = mutableSetOf<String>()

            // .use{} automatically closes the cursor when done, even if something goes wrong.
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                val nameIndex   = cursor.getColumnIndexOrThrow(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numberIndex = cursor.getColumnIndexOrThrow(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
                val photoIndex  = cursor.getColumnIndexOrThrow(android.provider.ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)

                while (cursor.moveToNext()) {
                    val name     = cursor.getString(nameIndex)   ?: ""
                    val number   = cursor.getString(numberIndex) ?: ""
                    val photoUri = cursor.getString(photoIndex)
                    val trimmed  = number.trim()
                    // Skip duplicates so each phone number only appears once.
                    if (trimmed.isNotBlank() && seenNumbers.add(trimmed)) {
                        contacts.add(ContactEntry(name, trimmed, photoUri))
                    }
                }
            }
            contacts.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
    }
}
