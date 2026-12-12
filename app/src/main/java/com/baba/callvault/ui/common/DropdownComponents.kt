/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.*
import androidx.compose.ui.tooling.preview.Preview
import com.baba.callvault.ui.theme.CallVaultTheme

/**
 * A key/label/description/etc... data class used to populate dropdown menus.
 *
 * @property key         Machine-readable identifier, identifies the selection in the data layer persisted.
 * @property label       Human-readable text shown inside the dropdown field.
 * @property description Optional one-line description shown below the dropdown for the selected item.
 * @property enabled     Whether this item can be selected; `false` grays it out and disables clicks.
 */
data class OptionItem(
    val key: String,
    val label: String,
    val description: String? = null,
    val enabled: Boolean = true
)

/**
 * A Material 3 [ExposedDropdownMenuBox]-based dropdown field.
 *
 * @param label            Text label shown above the field.
 * @param selected         The currently selected [OptionItem].
 * @param options          All available options shown in the dropdown menu.
 * @param onOptionSelected Called with the chosen [OptionItem] when the user picks a new option.
 * @param modifier         Optional layout modifier forwarded to the root [ExposedDropdownMenuBox].
 * @param enabled          When `false`, the field is greyed out and can't be opened (e.g. while a
 *                         selection is being applied). Defaults to `true`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun M3DropdownField(
    label: String,
    selected: OptionItem,
    options: List<OptionItem>,
    onOptionSelected: (OptionItem) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    var expanded by remember { mutableStateOf(false) }
    // Never leave the menu open once the field is disabled mid-interaction.
    if (!enabled && expanded) expanded = false

    ExposedDropdownMenuBox(
        expanded         = expanded,
        onExpandedChange = { if (enabled) expanded = !expanded },
        modifier         = modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        OutlinedTextField(
            value         = selected.label,
            onValueChange = {},
            readOnly      = true,
            enabled       = enabled,
            singleLine    = true,
            maxLines      = 1,
            label         = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon  = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            colors        = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
            modifier      = Modifier.menuAnchor(type = ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = enabled).fillMaxWidth()
        )
        ExposedDropdownMenu(
            expanded         = expanded,
            onDismissRequest = { expanded = false },
            shape            = RoundedCornerShape(DROPDOWN_MENU_CORNER),
            containerColor   = MaterialTheme.colorScheme.surfaceContainerHighest,
            tonalElevation   = 0.dp,
            shadowElevation  = DROPDOWN_MENU_SHADOW,
        ) {
            Column(
                modifier = Modifier.padding(DROPDOWN_MENU_PADDING),
                verticalArrangement = Arrangement.spacedBy(DROPDOWN_ROW_SPACING),
            ) {
                options.forEach { option ->
                    M3DropdownRow(
                        option     = option,
                        isSelected = option.key == selected.key,
                        onClick    = {
                            if (option.enabled) {
                                onOptionSelected(option)
                                expanded = false
                            }
                        },
                    )
                }
            }
        }
    }
}

/** One option row: a filled pill when selected, a quiet row otherwise; labels stay aligned. */
@Composable
private fun M3DropdownRow(option: OptionItem, isSelected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val background = if (isSelected) scheme.primary else Color.Transparent
    val contentColor = when {
        isSelected -> scheme.onPrimary
        option.enabled -> scheme.onSurface
        else -> scheme.onSurface.copy(alpha = DISABLED_ALPHA)
    }
    val supportingColor = when {
        isSelected -> scheme.onPrimary.copy(alpha = SELECTED_SUPPORTING_ALPHA)
        option.enabled -> scheme.onSurfaceVariant
        else -> scheme.onSurface.copy(alpha = DISABLED_ALPHA)
    }
    val shape = RoundedCornerShape(if (isSelected) DROPDOWN_SELECTED_CORNER else DROPDOWN_ROW_CORNER)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = DROPDOWN_ROW_MIN_HEIGHT)
            .clip(shape)
            .background(background)
            .selectable(
                selected = isSelected,
                enabled  = option.enabled,
                role     = Role.RadioButton,
                onClick  = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(modifier = Modifier.size(DROPDOWN_CHECK_SLOT)) {
            if (isSelected) {
                // contentDescription is null on purpose: the row's selected semantics carry the meaning.
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(DROPDOWN_CHECK_SLOT).testTag(DROPDOWN_CHECK_TAG),
                )
            }
        }
        Column {
            Text(option.label, color = contentColor, style = MaterialTheme.typography.bodyLarge)
            option.description?.let { desc ->
                Text(desc, color = supportingColor, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

internal val DROPDOWN_MENU_CORNER = 16.dp
internal val DROPDOWN_MENU_SHADOW = 8.dp
private val DROPDOWN_MENU_PADDING = 4.dp
private val DROPDOWN_ROW_SPACING = 2.dp
private val DROPDOWN_ROW_MIN_HEIGHT = 56.dp
private val DROPDOWN_SELECTED_CORNER = 12.dp
private val DROPDOWN_ROW_CORNER = 4.dp
private val DROPDOWN_CHECK_SLOT = 20.dp
private const val DISABLED_ALPHA = 0.38f
private const val SELECTED_SUPPORTING_ALPHA = 0.8f
internal const val DROPDOWN_CHECK_TAG = "dropdown_check"

@Preview(showBackground = true)
@Composable
fun PreviewM3DropdownField() {
    val options = listOf(
        OptionItem("opt1", "Standard Option", "Description for option 1"),
        OptionItem("opt2", "Another Option", "Description for option 2"),
        OptionItem("opt3", "Disabled Option", "This cannot be selected", enabled = false)
    )
    CallVaultTheme(darkTheme = false) {
        Surface {
            M3DropdownField(
                label = "Select an option",
                selected = options[0],
                options = options,
                onOptionSelected = {},
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
