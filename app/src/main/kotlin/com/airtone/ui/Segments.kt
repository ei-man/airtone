package com.airtone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp

/**
 * A one-tap choice; each option gets its own [tag]. None is shown chosen when
 * [selected] is null. [compact] fits it inside a speaker card.
 */
@Composable
fun <T> Segments(
    options: List<T>,
    selected: T?,
    label: (T) -> String,
    tag: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    compact: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(if (compact) 12.dp else 14.dp))
            .background(scheme.surfaceVariant)
            .padding(3.dp),
    ) {
        options.forEach { option ->
            val chosen = option == selected
            Text(
                text = label(option),
                style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
                color = if (chosen) scheme.onPrimary else scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(if (compact) 9.dp else 11.dp))
                    .background(if (chosen) scheme.primary else Color.Transparent)
                    .selectable(selected = chosen, enabled = enabled, role = Role.RadioButton) { onSelect(option) }
                    .padding(vertical = if (compact) 6.dp else 9.dp)
                    .testTag(tag(option)),
            )
        }
    }
}
