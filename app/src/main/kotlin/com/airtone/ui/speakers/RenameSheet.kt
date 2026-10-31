package com.airtone.ui.speakers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airtone.model.Receiver
import kotlinx.coroutines.launch

/**
 * Renaming in a sheet above the keyboard, with the speaker's card as the list
 * will show it under the name being typed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RenameSheet(
    receiver: Receiver,
    controls: SpeakerControls,
    onDismiss: () -> Unit,
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val close = { scope.launch { state.hide() }.invokeOnCompletion { onDismiss() } }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        RenameSheetContent(
            receiver = receiver,
            controls = controls,
            onSaved = { close() },
            onCancel = { close() },
        )
    }
}

/** The sheet without its window, which previews and render tests can't reach. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RenameSheetContent(
    receiver: Receiver,
    controls: SpeakerControls,
    onSaved: () -> Unit,
    onCancel: () -> Unit,
    focus: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    // All selected, so typing replaces the name.
    var value by remember {
        mutableStateOf(TextFieldValue(receiver.displayName, TextRange(0, receiver.displayName.length)))
    }
    val typed = value.text.trim()
    // The original name kept as it is sets no nickname.
    val save = {
        controls.onNicknameChange(receiver.id, if (typed == receiver.name) "" else typed)
        onSaved()
    }
    val setName = { name: String -> value = TextFieldValue(name, TextRange(name.length)) }
    val focusRequester = remember { FocusRequester() }
    if (focus) LaunchedEffect(Unit) { focusRequester.requestFocus() }

    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
        Text(
            text = "RENAME SPEAKER",
            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp),
            color = scheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        // A picture of the card: a tap on it mustn't start a stream.
        Box(
            Modifier
                .clearAndSetSemantics {}
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                },
        ) {
            SpeakerPreview(receiver.withNickname(typed.takeIf { it.isNotEmpty() && it != receiver.name }), controls)
        }
        Spacer(Modifier.height(16.dp))
        TextField(
            value = value,
            onValueChange = { value = it },
            singleLine = true,
            textStyle = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
            placeholder = { Text(receiver.name, style = MaterialTheme.typography.headlineSmall) },
            trailingIcon = if (value.text.isNotEmpty()) {
                {
                    IconButton(onClick = { setName("") }) {
                        Icon(Icons.Outlined.Close, contentDescription = "Clear")
                    }
                }
            } else {
                null
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { save() }),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                focusedIndicatorColor = scheme.primary,
                unfocusedIndicatorColor = scheme.outline,
            ),
            modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
        )
        Spacer(Modifier.height(16.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (typed != receiver.name) {
                SuggestionChip(
                    onClick = { setName(receiver.name) },
                    label = { Text(receiver.name, maxLines = 1) },
                    icon = { Icon(Icons.Outlined.Refresh, contentDescription = "Back to", Modifier.size(16.dp)) },
                    shape = CircleShape,
                    border = BorderStroke(1.5.dp, scheme.outline),
                    colors = SuggestionChipDefaults.suggestionChipColors(
                        labelColor = scheme.onSurface,
                        iconContentColor = scheme.onSurface,
                    ),
                )
            }
            ROOMS.forEach { room ->
                SuggestionChip(
                    onClick = { setName(room) },
                    label = { Text(room) },
                    shape = CircleShape,
                    border = null,
                    colors = SuggestionChipDefaults.suggestionChipColors(
                        containerColor = scheme.surfaceVariant,
                        labelColor = scheme.onSurface,
                    ),
                )
            }
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = onCancel,
                colors = ButtonDefaults.buttonColors(
                    containerColor = scheme.surfaceVariant,
                    contentColor = scheme.onSurface,
                ),
                modifier = Modifier.weight(1f).height(48.dp),
            ) { Text("Cancel") }
            Button(
                onClick = save,
                modifier = Modifier.weight(1f).height(48.dp),
            ) { Text("Save") }
        }
    }
}

private val ROOMS = listOf("Living room", "Kitchen", "Bedroom", "Office", "TV")
