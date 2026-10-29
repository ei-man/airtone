package com.airtone.settings

import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.airtone.capture.CaptureChoice
import com.airtone.capture.CaptureSource
import com.airtone.model.AirPlayVersion
import com.airtone.model.BufferDepth
import com.airtone.model.Protocol
import com.airtone.model.ReconnectWindow
import com.airtone.ui.theme.ThemeColor
import com.airtone.ui.theme.ThemeMode
import com.airtone.ui.theme.ThemeStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "airtone")

/** Persisted user settings: [Flow]s for the UI, [blockingRead] for the streaming threads. */
class AirToneSettings(context: Context) {

    private val store = context.applicationContext.dataStore

    /** Mutes the phone while streaming; on by default, as the speaker lags it. */
    val silenceThisPhone: Flow<Boolean> = store.data.map { it[SILENCE] ?: true }

    suspend fun setSilenceThisPhone(enabled: Boolean) {
        store.edit { it[SILENCE] = enabled }
    }

    /** Stored by name, so retuning a palette doesn't change a saved choice. */
    val themeColor: Flow<ThemeColor> = store.data.map { ThemeColor.fromName(it[THEME_COLOR]) }

    suspend fun setThemeColor(color: ThemeColor) {
        store.edit { it[THEME_COLOR] = color.name }
    }

    /** The theme while the phone is light, which may well be dark. */
    val themeWhenLight: Flow<ThemeMode> =
        store.data.map { ThemeMode.fromName(it[THEME_WHEN_LIGHT], ThemeMode.WHEN_LIGHT) }

    suspend fun setThemeWhenLight(mode: ThemeMode) {
        store.edit { it[THEME_WHEN_LIGHT] = mode.name }
    }

    val themeWhenDark: Flow<ThemeMode> =
        store.data.map { ThemeMode.fromName(it[THEME_WHEN_DARK], ThemeMode.WHEN_DARK) }

    suspend fun setThemeWhenDark(mode: ThemeMode) {
        store.edit { it[THEME_WHEN_DARK] = mode.name }
    }

    val themeStyle: Flow<ThemeStyle> = store.data.map { ThemeStyle.fromName(it[THEME_STYLE]) }

    suspend fun setThemeStyle(style: ThemeStyle) {
        store.edit { it[THEME_STYLE] = style.name }
    }

    /** The colour behind [ThemeColor.CUSTOM], kept when another is chosen. */
    val customColor: Flow<Color> =
        store.data.map { prefs -> prefs[CUSTOM_COLOR]?.let(::Color) ?: ThemeColor.DEFAULT_CUSTOM }

    suspend fun setCustomColor(color: Color) {
        store.edit {
            it[CUSTOM_COLOR] = color.toArgb()
            it[THEME_COLOR] = ThemeColor.CUSTOM.name
        }
    }

    /** The screen-capture explanation is shown once; the system dialog, every session. */
    val captureExplained: Flow<Boolean> = store.data.map { it[CAPTURE_EXPLAINED] ?: false }

    suspend fun setCaptureExplained(explained: Boolean) {
        store.edit { it[CAPTURE_EXPLAINED] = explained }
    }

    /**
     * The microphone and notifications are asked once at first launch; a stream
     * start asks again for any refused.
     */
    val permissionsAsked: Flow<Boolean> = store.data.map { it[PERMISSIONS_ASKED] ?: false }

    suspend fun setPermissionsAsked() {
        store.edit { it[PERMISSIONS_ASKED] = true }
    }

    /** Only the package name: the label goes stale on a rename or language change. */
    val captureChoice: Flow<CaptureChoice> = store.data.map { preferences ->
        val app = preferences[CAPTURE_APP]
        val source = when (preferences[CAPTURE_SOURCE]) {
            SOURCE_SYSTEM -> CaptureSource.SystemAudio
            SOURCE_APP -> app?.let { CaptureSource.App(it) }
            else -> null
        }
        CaptureChoice(source, app)
    }

    suspend fun setCaptureSource(source: CaptureSource) {
        store.edit { preferences ->
            when (source) {
                CaptureSource.SystemAudio -> preferences[CAPTURE_SOURCE] = SOURCE_SYSTEM
                is CaptureSource.App -> {
                    preferences[CAPTURE_SOURCE] = SOURCE_APP
                    preferences[CAPTURE_APP] = source.packageName
                }
            }
        }
    }

    /** Drops an app that is no longer installed, so the picker stops offering it. */
    suspend fun forgetCaptureApp() {
        store.edit { preferences ->
            preferences.remove(CAPTURE_APP)
            if (preferences[CAPTURE_SOURCE] == SOURCE_APP) preferences.remove(CAPTURE_SOURCE)
        }
    }

    /**
     * Shows the protocol detail: codecs, buffers, stats and the log.
     * Off by default, so a working app doesn't look like a diagnostic tool.
     */
    val showTechnicalDetails: Flow<Boolean> = store.data.map { it[TECHNICAL] ?: false }

    suspend fun setShowTechnicalDetails(enabled: Boolean) {
        store.edit { it[TECHNICAL] = enabled }
    }

    /** The group slider keeps the balance between speakers, or sets one level. */
    val scaleGroupVolume: Flow<Boolean> = store.data.map { it[SCALE_GROUP_VOLUME] ?: true }

    suspend fun setScaleGroupVolume(scale: Boolean) {
        store.edit { it[SCALE_GROUP_VOLUME] = scale }
    }

    /**
     * Which AirPlay to speak; see [AirPlayVersion]. Changing it forgets every
     * receiver remembered as AirPlay 1 only, so Automatic tries AirPlay 2 again.
     */
    val airPlayVersion: Flow<AirPlayVersion> =
        store.data.map { AirPlayVersion.fromName(it[AIRPLAY_VERSION]) }

    suspend fun setAirPlayVersion(version: AirPlayVersion) {
        store.edit { preferences ->
            preferences[AIRPLAY_VERSION] = version.name
            preferences.asMap().keys
                .filter { it.name.startsWith(AIRPLAY1_ONLY_PREFIX) }
                .forEach { preferences.remove(booleanPreferencesKey(it.name)) }
        }
    }

    /** AirPlay 2 failed where AirPlay 1 worked: skip the failing attempt from now on. */
    fun airPlay1OnlyFor(receiverId: String): Flow<Boolean> =
        store.data.map { it[booleanPreferencesKey(AIRPLAY1_ONLY_PREFIX + receiverId)] ?: false }

    suspend fun setAirPlay1Only(receiverId: String) {
        store.edit { it[booleanPreferencesKey(AIRPLAY1_ONLY_PREFIX + receiverId)] = true }
    }

    val bufferDepth: Flow<BufferDepth> = store.data.map { BufferDepth.fromName(it[BUFFER_DEPTH]) }

    suspend fun setBufferDepth(depth: BufferDepth) {
        store.edit { it[BUFFER_DEPTH] = depth.name }
    }

    val reconnectWindow: Flow<ReconnectWindow> =
        store.data.map { ReconnectWindow.fromStored(it[RECONNECT_WINDOW]) }

    suspend fun setReconnectWindow(window: ReconnectWindow) {
        store.edit { it[RECONNECT_WINDOW] = window.stored }
    }

    /**
     * The last level per speaker. One key per receiver: ids are mDNS names, with
     * no safe delimiter for an encoded map.
     */
    val receiverVolumes: Flow<Map<String, Int>> = store.data.map { preferences ->
        buildMap {
            preferences.asMap().forEach { (key, value) ->
                if (key.name.startsWith(VOLUME_PREFIX) && value is Int) {
                    put(key.name.removePrefix(VOLUME_PREFIX), value)
                }
            }
        }
    }

    suspend fun setReceiverVolume(receiverId: String, level: Int) {
        store.edit { it[intPreferencesKey(VOLUME_PREFIX + receiverId)] = level }
    }

    /** The protocol chosen per receiver, for those that speak more than one; absent means AirPlay. */
    val receiverProtocols: Flow<Map<String, Protocol>> = store.data.map { preferences ->
        buildMap {
            preferences.asMap().forEach { (key, value) ->
                if (key.name.startsWith(PROTOCOL_PREFIX)) {
                    Protocol.fromName(value as? String)?.let { put(key.name.removePrefix(PROTOCOL_PREFIX), it) }
                }
            }
        }
    }

    suspend fun setReceiverProtocol(receiverId: String, protocol: Protocol) {
        store.edit { it[stringPreferencesKey(PROTOCOL_PREFIX + receiverId)] = protocol.name }
    }

    val receiverNicknames: Flow<Map<String, String>> = store.data.map { preferences ->
        buildMap {
            preferences.asMap().forEach { (key, value) ->
                if (key.name.startsWith(NICKNAME_PREFIX) && value is String) {
                    put(key.name.removePrefix(NICKNAME_PREFIX), value)
                }
            }
        }
    }

    /** A blank [nickname] goes back to the advertised name. */
    suspend fun setReceiverNickname(receiverId: String, nickname: String) {
        val key = stringPreferencesKey(NICKNAME_PREFIX + receiverId)
        store.edit { if (nickname.isBlank()) it.remove(key) else it[key] = nickname.trim() }
    }

    /**
     * Per-receiver trim on the DLNA lead-in, in milliseconds. Positive plays the
     * renderer later; negative earlier, to cover its own output latency.
     */
    val dlnaOffsets: Flow<Map<String, Int>> = store.data.map { preferences ->
        buildMap {
            preferences.asMap().forEach { (key, value) ->
                if (key.name.startsWith(DLNA_OFFSET_PREFIX) && value is Int) {
                    put(key.name.removePrefix(DLNA_OFFSET_PREFIX), value)
                }
            }
        }
    }

    fun dlnaOffsetFor(receiverId: String): Flow<Int> =
        store.data.map { it[intPreferencesKey(DLNA_OFFSET_PREFIX + receiverId)] ?: 0 }

    suspend fun setDlnaOffset(receiverId: String, millis: Int) {
        store.edit { it[intPreferencesKey(DLNA_OFFSET_PREFIX + receiverId)] = millis }
    }

    /** For the streaming threads. Never on the main thread: the first read touches disk. */
    fun <T> blockingRead(setting: Flow<T>): T = runBlocking { setting.first() }

    private companion object {
        val SILENCE = booleanPreferencesKey("silence_this_phone")
        val TECHNICAL = booleanPreferencesKey("show_technical_details")
        val CAPTURE_EXPLAINED = booleanPreferencesKey("capture_explained")
        val PERMISSIONS_ASKED = booleanPreferencesKey("permissions_asked")
        val THEME_COLOR = stringPreferencesKey("theme_color")
        val CUSTOM_COLOR = intPreferencesKey("custom_color")
        val THEME_WHEN_LIGHT = stringPreferencesKey("theme_when_light")
        val THEME_WHEN_DARK = stringPreferencesKey("theme_when_dark")
        val THEME_STYLE = stringPreferencesKey("theme_style")
        val BUFFER_DEPTH = stringPreferencesKey("buffer_depth")
        val RECONNECT_WINDOW = longPreferencesKey("reconnect_window_seconds")
        val SCALE_GROUP_VOLUME = booleanPreferencesKey("scale_group_volume")
        val CAPTURE_SOURCE = stringPreferencesKey("capture_source")
        val CAPTURE_APP = stringPreferencesKey("capture_app")
        val AIRPLAY_VERSION = stringPreferencesKey("airplay_version")
        const val VOLUME_PREFIX = "receiver_volume."
        const val PROTOCOL_PREFIX = "receiver_protocol."
        const val NICKNAME_PREFIX = "receiver_nickname."
        const val DLNA_OFFSET_PREFIX = "dlna_offset."
        const val AIRPLAY1_ONLY_PREFIX = "airplay1_only."
        const val SOURCE_SYSTEM = "system"
        const val SOURCE_APP = "app"
    }
}
