package com.airtone.ui.speakers

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.airtone.ui.theme.LocalLook
import com.airtone.ui.theme.Look
import com.airtone.ui.theme.SliderStyle
import com.airtone.ui.theme.lookSwitchColors
import kotlin.math.roundToInt

// Slider's thumb and track slots.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VolumeSlider(
    level: Int,
    description: String,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    // False when not connected: the level is a request, not a reading.
    active: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val levelStyle = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        val look = LocalLook.current
        if (look.material) {
            Slider(
                value = level.toFloat(),
                onValueChange = { onChange(it.roundToInt()) },
                valueRange = 0f..100f,
                colors = if (active) {
                    SliderDefaults.colors()
                } else {
                    SliderDefaults.colors(
                        thumbColor = scheme.outline,
                        activeTrackColor = scheme.outline,
                    )
                },
                modifier = Modifier.weight(1f).semantics { contentDescription = description },
            )
        } else {
            Slider(
                value = level.toFloat(),
                onValueChange = { onChange(it.roundToInt()) },
                valueRange = 0f..100f,
                thumb = { LookThumb(look, active) },
                track = { state -> LookTrack(look, active, state.value / 100f) },
                modifier = Modifier.weight(1f).semantics { contentDescription = description },
            )
        }
        // Sized for "100" with even-width digits, so the slider never shifts.
        Box(contentAlignment = Alignment.CenterEnd, modifier = Modifier.padding(start = 12.dp)) {
            Text(
                text = "100",
                style = levelStyle,
                color = Color.Transparent,
                modifier = Modifier.clearAndSetSemantics {},
            )
            Text(
                text = level.toString(),
                style = levelStyle,
                color = if (active) scheme.onSurface else scheme.onSurfaceVariant,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/** The switch on each row; stock, in the look's colours. */
@Composable
internal fun PlaySwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val glow = LocalLook.current.glow?.takeIf { checked }
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        colors = lookSwitchColors(),
        modifier = modifier.then(
            if (glow == null) {
                Modifier
            } else {
                Modifier.drawBehind {
                    val track = Size(SWITCH_WIDTH.toPx(), 32.dp.toPx())
                    translate((size.width - track.width) / 2, (size.height - track.height) / 2) {
                        glow(glow, CircleShape, track, spread = 10.dp)
                    }
                }
            },
        ),
    )
}

@Composable
private fun LookThumb(look: Look, active: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val color = if (active) scheme.tertiary else scheme.onSurfaceVariant
    when (look.slider) {
        SliderStyle.BAR -> Spacer(Modifier.size(width = 0.dp, height = 20.dp))
        SliderStyle.ROUND -> Box(
            Modifier
                .size(20.dp)
                .then(if (active) Modifier.drawBehind { drawCircle(color.copy(alpha = 0.25f), radius = size.minDimension / 2 + 5.dp.toPx()) } else Modifier)
                .background(color, CircleShape),
        )
        SliderStyle.THIN -> Box(
            Modifier
                .size(22.dp)
                .then(
                    if (active) {
                        Modifier
                            .drawBehind { drawCircle(color.copy(alpha = 0.25f), radius = size.minDimension / 2 + 4.dp.toPx()) }
                            .background(color, CircleShape)
                    } else {
                        Modifier
                            .shadow(2.dp, CircleShape)
                            .background(scheme.surfaceContainer, CircleShape)
                            .border(2.dp, scheme.outline, CircleShape)
                    },
                ),
        )
    }
}

@Composable
private fun LookTrack(look: Look, active: Boolean, fraction: Float) {
    val scheme = MaterialTheme.colorScheme
    val height = when (look.slider) {
        SliderStyle.ROUND -> 8.dp
        SliderStyle.THIN -> 4.dp
        SliderStyle.BAR -> 14.dp
    }
    val fill = if (active) look.sliderFill ?: SolidColor(scheme.primary) else SolidColor(scheme.outline)
    val glow = look.glow?.takeIf { active }
    Canvas(Modifier.fillMaxWidth().height(height)) {
        val corner = CornerRadius(if (look.slider == SliderStyle.BAR) 3.dp.toPx() else size.height / 2)
        drawRoundRect(scheme.surfaceVariant, cornerRadius = corner)
        val filled = Size(size.width * fraction.coerceIn(0f, 1f), size.height)
        if (glow != null) glow(glow, CircleShape, filled, spread = 8.dp)
        drawRoundRect(fill, size = filled, cornerRadius = corner)
    }
}

private val SWITCH_WIDTH = 52.dp
