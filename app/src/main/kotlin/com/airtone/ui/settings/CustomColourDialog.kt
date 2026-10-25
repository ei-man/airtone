package com.airtone.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.ThemeColor
import com.airtone.ui.theme.ThemeMode
import com.airtone.ui.theme.ThemeStyle

/**
 * Any colour, by hue, saturation and brightness or as hex. The dialog wears the
 * theme the colour makes, so it is its own preview.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CustomColourDialog(
    initial: Color,
    mode: ThemeMode,
    style: ThemeStyle,
    onPick: (Color) -> Unit,
    onDismiss: () -> Unit,
) {
    val hsv = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(initial.toArgb(), it) } }
    var hue by remember { mutableFloatStateOf(hsv[0]) }
    var saturation by remember { mutableFloatStateOf(hsv[1]) }
    var brightness by remember { mutableFloatStateOf(hsv[2]) }
    val picked = Color.hsv(hue, saturation, brightness)
    var hex by remember { mutableStateOf(picked.hex()) }

    fun set(h: Float = hue, s: Float = saturation, v: Float = brightness) {
        hue = h
        saturation = s
        brightness = v
        hex = Color.hsv(h, s, v).hex()
    }

    val dark = mode.isDark
    AirToneTheme(themeColor = ThemeColor.CUSTOM, customColor = picked, mode = mode, style = style) {
        val shown = MaterialTheme.colorScheme.primary
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Custom colour") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(picked)
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                        )
                        Switch(checked = true, onCheckedChange = null)
                        OutlinedTextField(
                            value = hex,
                            onValueChange = { text ->
                                hex = text
                                parseHex(text)?.let { color ->
                                    android.graphics.Color.colorToHSV(color.toArgb(), hsv)
                                    hue = hsv[0]
                                    saturation = hsv[1]
                                    brightness = hsv[2]
                                }
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.Characters,
                                keyboardType = KeyboardType.Ascii,
                            ),
                            modifier = Modifier.weight(1f).testTag("custom_colour_hex"),
                        )
                    }
                    if (shown.toArgb() != picked.toArgb()) {
                        Text(
                            text = if (dark) {
                                "Lightened on dark backgrounds, so it stays readable."
                            } else {
                                "Darkened on light backgrounds, so it stays readable."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    GradientSlider(
                        label = "Hue",
                        value = hue,
                        range = 0f..360f,
                        brush = Brush.horizontalGradient(
                            (0..6).map { Color.hsv(it * 60f % 360f, 1f, 1f) },
                        ),
                        onChange = { set(h = it) },
                    )
                    GradientSlider(
                        label = "Saturation",
                        value = saturation,
                        range = 0f..1f,
                        brush = Brush.horizontalGradient(
                            listOf(Color.hsv(hue, 0f, brightness), Color.hsv(hue, 1f, brightness)),
                        ),
                        onChange = { set(s = it) },
                    )
                    GradientSlider(
                        label = "Brightness",
                        value = brightness,
                        range = 0f..1f,
                        brush = Brush.horizontalGradient(
                            listOf(Color.Black, Color.hsv(hue, saturation, 1f)),
                        ),
                        onChange = { set(v = it) },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { onPick(picked) }) { Text("Use colour") }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            },
        )
    }
}

/** A slider whose track shows what moving it does. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GradientSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    brush: Brush,
    onChange: (Float) -> Unit,
) {
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = range,
            track = {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(12.dp)
                        .clip(CircleShape)
                        .background(brush),
                )
            },
            colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.testTag("custom_colour_${label.lowercase()}"),
        )
    }
}

private fun Color.hex() = "#%06X".format(toArgb() and 0xFFFFFF)

private fun parseHex(text: String): Color? {
    val digits = text.trim().removePrefix("#")
    if (digits.length != 6) return null
    return digits.toIntOrNull(16)?.let { Color(0xFF000000.toInt() or it) }
}
