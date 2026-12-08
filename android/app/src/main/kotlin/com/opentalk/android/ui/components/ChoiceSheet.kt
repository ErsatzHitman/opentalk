package com.opentalk.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.opentalk.android.R

/** One entry of a choice list. [recommended] shows the localised "Recommended" badge before [description]. */
data class ChoiceOption(
    val id: String,
    val label: String,
    val description: String? = null,
    val recommended: Boolean = false,
)

/** A bottom sheet with a single-choice list; the caller dismisses after [onSelect]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChoiceSheet(
    title: String,
    options: List<ChoiceOption>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        LazyColumn(Modifier.selectableGroup()) {
            items(options, key = { it.id }) { option ->
                ChoiceRow(option, option.id == selectedId) { onSelect(option.id) }
            }
        }
    }
}

/** Radio rows without a sheet, for short lists inside a screen (model choice). */
@Composable
fun RadioGroup(options: List<ChoiceOption>, selectedId: String?, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.selectableGroup()) {
        options.forEach { option -> ChoiceRow(option, option.id == selectedId) { onSelect(option.id) } }
    }
}

@Composable
private fun ChoiceRow(option: ChoiceOption, selected: Boolean, onClick: () -> Unit) {
    val recommended = stringResource(R.string.ui_recommended)
    val support = listOfNotNull(recommended.takeIf { option.recommended }, option.description).joinToString(" · ")
    ListItem(
        modifier = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        headlineContent = { Text(option.label) },
        supportingContent = if (support.isNotEmpty()) {
            { Text(support) }
        } else {
            null
        },
        leadingContent = { RadioButton(selected = selected, onClick = null) },
    )
}
