/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.graphics.ImageDecoder
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import com.baba.callvault.ui.theme.CallVaultTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.baba.callvault.R
import com.baba.callvault.ui.viewmodels.ContactPickerEdits

/**
 * A single device contact entry shown in [ContactSelectionDialog].
 *
 * @param name     The contact's display name from the Contacts provider.
 * @param number   The phone number associated with this entry (used as the selection key).
 * @param photoUri Content URI of the contact's thumbnail photo, or null if none exists.
 */
data class ContactEntry(
    val name: String,
    val number: String,
    val photoUri: String? = null
)

/**
 * Full-screen dialog that lets the user select one or more contacts from a searchable list.
 *
 * @param title            Heading text shown at the top of the dialog.
 * @param contacts         Full list of device contacts to display.
 * @param edits            The ticks and search of this open picker, held by the ViewModel (N2-139).
 * @param onConfirm        Called with the final [Set] of selected numbers when the user taps OK.
 * @param onDismiss        Called when the user taps Cancel or dismisses the dialog.
 * @param modifier         Optional layout modifier for the dialog [Surface].
 */

@Composable
fun ContactSelectionDialog(
    title: String,
    contacts: List<ContactEntry>,
    edits: ContactPickerEdits,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ContactSelectionContent(
            title = title,
            contacts = contacts,
            edits = edits,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            modifier = modifier
        )
    }
}

/**
 * The main content of the contact selection dialog, extracted to a separate composable for better
 * testability and to support Android Studio Preview.
 *
 * Shows every contact in [contacts] in a [LazyColumn] with a search bar at the top.
 *
 * @param title            Heading text shown at the top of the dialog.
 * @param contacts         Full list of device contacts to display.
 * @param edits            The ticks and search of this open picker, held by the ViewModel (N2-139).
 * @param onConfirm        Called with the final [Set] of selected numbers when the user taps OK.
 * @param onDismiss        Called when the user taps Cancel or dismisses the dialog.
 * @param modifier         Optional layout modifier for the root [Surface].
 */
@Composable
fun ContactSelectionContent(
    title: String,
    contacts: List<ContactEntry>,
    edits: ContactPickerEdits,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    // The ticks and the search live in the ViewModel's open picker (N2-139), so a rotation keeps them.
    val searchQuery = edits.query
    val selectedNumbers = edits.ticks

    val filteredContacts = remember(searchQuery, contacts) { PickerBulk.shown(contacts, searchQuery) }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        shape = MaterialTheme.shapes.extraLarge,
        tonalElevation = 6.dp
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(24.dp)
            )

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { edits.query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                placeholder = { Text(stringResource(R.string.contact_search_hint)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                shape = CircleShape,
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surface
                )
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                items(
                    items = filteredContacts,
                    key = { it.number } // Stable key enables efficient diffing in LazyColumn.
                ) { contact ->
                    val isSelected = selectedNumbers.contains(contact.number)

                    ContactListItem(
                        contact = contact,
                        isSelected = isSelected,
                        onToggle = {
                            // Directly mutate the observable list. Because selectedNumbers is
                            // a mutableStateListOf, Compose triggers a refresh (recompose)
                            // only for this item's row — not the entire list.
                            if (isSelected) {
                                selectedNumbers.remove(contact.number)
                            } else {
                                selectedNumbers.add(contact.number)
                            }
                        }
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // N2-025: the button acts on the contacts the search shows, never on the hidden ones.
                val shownNumbers = remember(filteredContacts) { filteredContacts.map { it.number } }
                val isAllSelected = PickerBulk.allShownSelected(selectedNumbers, shownNumbers)
                val searching = searchQuery.isNotBlank()
                TextButton(
                    enabled = PickerBulk.canToggle(shownNumbers),
                    onClick = { edits.toggleShown(shownNumbers) }
                ) {
                    Text(
                        stringResource(
                            when {
                                searching && isAllSelected -> R.string.g09_contact_unselect_shown
                                searching -> R.string.g09_contact_select_shown
                                isAllSelected -> R.string.contact_unselect_all
                                else -> R.string.contact_select_all
                            }
                        )
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Cancel is the plain, safe choice, as in ConfirmDialog (N2-140).
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.general_cancel))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            // Convert the observable list back to an immutable Set for the callback.
                            onConfirm(selectedNumbers.toSet())
                        }
                    ) {
                        Text(stringResource(R.string.general_ok))
                    }
                }
            }
        }
    }
}

/**
 * A single row in the contact selection list.
 *
 * @param contact    The contact to display.
 * @param isSelected Whether this contact is currently in the selection set.
 * @param onToggle   Called when the user taps the row to flip the selection.
 */
@Composable
private fun ContactListItem(
    contact: ContactEntry,
    isSelected: Boolean,
    onToggle: () -> Unit
) {
    // Smooth M3 background colour transition when the selection state changes.
    val backgroundColor by animateColorAsState(
        targetValue = if (isSelected)
            MaterialTheme.colorScheme.secondaryContainer
        else
            Color.Transparent,
        label = "selection_bg_anim"
    )
    // Surface provides the correct background for dark-theme compatibility.
    Surface(
        modifier = Modifier
            .fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        ListItem(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = isSelected,
                    onValueChange = { onToggle() },
                    role = Role.Checkbox // Accessibility: Tells TalkBack this is a checkbox behavior
                )
                .background(backgroundColor),
            headlineContent = {
                Text(contact.name, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal)
            },
            supportingContent = { Text(contact.number) },
            leadingContent = { ContactAvatar(contact) },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent // Background is applied via the modifier above.
            )
        )
    }
}

/**
 * Circular avatar for a [ContactEntry].
 *
 * @param contact The contact whose avatar to render.
 */
@Composable
private fun ContactAvatar(contact: ContactEntry) {
    val context = LocalContext.current

    // produceState launches the image decode in the background and updates the state value
    // when done, triggering a refresh (recompose) of this item only.
    val contactBitmap by produceState<android.graphics.Bitmap?>(initialValue = null, contact.photoUri) {
        if (contact.photoUri != null) {
            value = withContext(Dispatchers.IO) {
                try {
                    val uri = contact.photoUri.toUri()
                    val source = ImageDecoder.createSource(context.contentResolver, uri)
                    ImageDecoder.decodeBitmap(source)
                } catch (e: Exception) {
                    null
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center
    ) {
        val bitmap = contactBitmap
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                text = contact.name.take(1).uppercase(),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
fun PreviewContactSelectionDialog() {
    val dummyContacts = listOf(
        ContactEntry("Alice Smith", "+1 555-0101", null),
        ContactEntry("Bob Johnson", "+1 555-0202", null),
        ContactEntry("Charlie Brown", "+1 555-0303", null),
        ContactEntry("David Wilson", "+1 555-0404", null)
    )
    val selectedContacts = setOf("+1 555-0202")

    CallVaultTheme(darkTheme = false) {
        ContactSelectionContent(
            title = stringResource(R.string.settings_select_contacts, selectedContacts.count()),
            contacts = dummyContacts,
            edits = ContactPickerEdits(selectedContacts),
            onConfirm = {},
            onDismiss = {}
        )
    }
}
