package com.airtone.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.access.LocalAccess
import com.airtone.access.LocalUpgrade
import com.airtone.access.tier
import com.airtone.model.Receiver
import com.airtone.ui.DetailScreen
import com.airtone.ui.Segments
import com.airtone.ui.iconRes
import com.airtone.ui.speakers.PlaySwitch
import com.airtone.ui.speakers.SpeakerCard
import com.airtone.ui.speakers.SpeakerListItem
import com.airtone.ui.speakers.VolumeSlider
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.Appearance
import com.airtone.ui.theme.Backdrop
import com.airtone.ui.theme.LocalLook
import com.airtone.ui.theme.look

@Composable
internal fun ThemeBrowser(
    current: AppTheme,
    appearance: Appearance,
    speakers: List<Receiver>,
    onAppearance: (Appearance) -> Unit,
    onApply: (AppTheme) -> Unit,
    onBack: () -> Unit,
) {
    val access = LocalAccess.current
    val upgrade = LocalUpgrade.current
    var preview by rememberSaveable { mutableStateOf<AppTheme?>(null) }
    val grid = rememberLazyGridState()
    val themes = remember { AppTheme.entries.sortedBy { it.tier } }
    val theme = preview
    val back = { if (theme == null) onBack() else preview = null }
    BackHandler(onBack = back)
    if (theme != null) {
        AirToneTheme(theme, appearance.isDark()) {
            Backdrop {
                DetailScreen(theme.label, back) { insets ->
                    Column(Modifier.fillMaxSize().padding(insets).padding(horizontal = 16.dp)) {
                        Text("Preview only. These controls won’t change playback.", style = MaterialTheme.typography.bodyMedium)
                        Column(
                            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (speakers.isEmpty()) {
                                PreviewSpeaker("Kitchen", R.drawable.ic_receiver_speaker, true)
                                PreviewSpeaker("Living Room", R.drawable.ic_receiver_tv, false)
                            } else {
                                speakers.forEachIndexed { index, speaker ->
                                    key(speaker.id) { PreviewSpeaker(speaker.displayName, speaker.kind.iconRes, index == 0) }
                                }
                            }
                        }
                        val locked = theme.tier > access.unlocked
                        Button(
                            onClick = { if (locked) upgrade(theme.tier) else onApply(theme) },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        ) {
                            Text(if (locked) "Unlock with ${theme.tier.label}" else "Apply")
                        }
                    }
                }
            }
        }
        return
    }

    DetailScreen("Look", back) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).padding(horizontal = 16.dp)) {
            Text("Light or dark", modifier = Modifier.padding(vertical = 8.dp))
            Segments(
                options = Appearance.entries,
                selected = appearance,
                label = { it.label },
                tag = { "setting_appearance_${it.name.lowercase()}" },
                onSelect = onAppearance,
            )
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                state = grid,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(vertical = 16.dp),
            ) {
                items(themes) { option ->
                    ThemeTile(option, current == option) { preview = option }
                }
            }
        }
    }
}

@Composable
private fun PreviewSpeaker(name: String, icon: Int, initiallyPlaying: Boolean) {
    var playing by remember { mutableStateOf(initiallyPlaying) }
    var volume by remember { mutableIntStateOf(35) }
    SpeakerCard(playing) {
        SpeakerListItem(
            name = name,
            nameColor = MaterialTheme.colorScheme.onSurface,
            leading = { Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.primary) },
            trailing = { PlaySwitch(playing, { playing = it }) },
            slider = { VolumeSlider(volume, "Preview volume for $name", { volume = it }, active = playing) },
        )
    }
}

@Composable
private fun ThemeTile(theme: AppTheme, current: Boolean, onClick: () -> Unit) {
    val look = theme.look(LocalLook.current.dark)
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    Column(
        Modifier.clip(shape).clickable(role = Role.Button, onClick = onClick).semantics { selected = current },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            Modifier.fillMaxWidth().clip(shape).drawBehind { look.backdrop.forEach { drawRect(it) } }
                .border(if (current) 3.dp else 1.dp, if (current) scheme.primary else scheme.outlineVariant, shape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val card = RoundedCornerShape(10.dp)
            Column(
                Modifier.fillMaxWidth().background(look.activeFill, card)
                    .then(look.activeEdge?.let { Modifier.border(1.dp, it, card) } ?: Modifier).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Icon(painterResource(R.drawable.ic_receiver_speaker), null, Modifier.size(16.dp), look.active.onSurface)
                    Box(Modifier.size(26.dp, 16.dp).background(look.active.primary, CircleShape).padding(3.dp)) {
                        Box(Modifier.align(Alignment.CenterEnd).size(10.dp).background(look.active.onPrimary, CircleShape))
                    }
                }
                Box(Modifier.fillMaxWidth().height(5.dp).background(look.active.surfaceVariant, CircleShape)) {
                    val fill = look.sliderFill ?: SolidColor(look.active.primary)
                    Box(Modifier.fillMaxWidth(0.6f).fillMaxHeight().background(fill, CircleShape))
                }
            }
            Box(Modifier.fillMaxWidth().height(30.dp).background(look.card, card).padding(horizontal = 10.dp)) {
                Icon(
                    painterResource(R.drawable.ic_receiver_tv),
                    contentDescription = null,
                    modifier = Modifier.align(Alignment.CenterStart).size(16.dp),
                    tint = look.scheme.onSurfaceVariant,
                )
            }
        }
        Text(theme.label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
        if (theme.tier > LocalAccess.current.owned) {
            Text(theme.tier.label, style = MaterialTheme.typography.labelSmall, color = scheme.primary)
        }
    }
}
