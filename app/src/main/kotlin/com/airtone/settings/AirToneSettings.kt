package com.airtone.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.airtone.capture.CaptureChoice
import com.airtone.capture.CaptureSource
import com.airtone.model.AirPlayVersion
import com.airtone.model.BufferDepth
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReconnectWindow
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.Appearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

// A truncated preferences file crashes DataStore on read until wiped; fall back cleanly.
private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "airtone",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

// Left out of backups: it describes this phone, not the user's choices.
private val Context.deviceStore: DataStore<Preferences> by preferencesDataStore(
    name = "airtone-device",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** Persisted user settings: [Flow]s for the UI, in-memory snapshot readers for the service. */
class AirToneSettings(context: Context) {

    private val store = context.applicationContext.dataStore
    private val deviceStore = context.applicationContext.deviceStore
    private val snapshotScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cached: StateFlow<Preferences?> =
        store.data.stateIn(snapshotScope, SharingStarted.Eagerly, null)
    private val deviceCached: StateFlow<Preferences?> =
        deviceStore.data.stateIn(snapshotScope, SharingStarted.Eagerly, null)

    private fun currentPreferences(): Preferences =
        cached.value ?: runBlocking(Dispatchers.IO) { store.data.first() }

    /** Mutes the phone while streaming; on by default, as the speaker lags it. */
    val silenceThisPhone: Flow<Boolean> = store.data.map { it[SILENCE] ?: true }

    suspend fun setSilenceThisPhone(enabled: Boolean) {
        store.edit { it[SILENCE] = enabled }
    }

    /** Stored by name, so retuning a theme doesn't change a saved choice. */
    val theme: Flow<AppTheme> = store.data.map { AppTheme.fromName(it[THEME]) }

    suspend fun setTheme(theme: AppTheme) {
        store.edit { it[THEME] = theme.name }
    }

    val appearance: Flow<Appearance> = store.data.map { Appearance.fromName(it[APPEARANCE]) }

    suspend fun setAppearance(appearance: Appearance) {
        store.edit { it[APPEARANCE] = appearance.name }
    }

    /** Reads deviceStore first and falls back to store so older installs keep their device flags. */
    private fun deviceFlag(key: Preferences.Key<Boolean>): Flow<Boolean> =
        combine(deviceStore.data, store.data) { device, main -> (device[key] ?: main[key]) ?: false }

    /** The screen-capture explanation is shown once; the system dialog, every session. */
    val captureExplained: Flow<Boolean> = deviceFlag(CAPTURE_EXPLAINED)

    suspend fun setCaptureExplained(explained: Boolean) {
        deviceStore.edit { it[CAPTURE_EXPLAINED] = explained }
    }

    /**
     * The microphone and notifications are asked once at first launch; a stream
     * start asks again for any refused.
     */
    val permissionsAsked: Flow<Boolean> = deviceFlag(PERMISSIONS_ASKED)

    suspend fun setPermissionsAsked() {
        deviceStore.edit { it[PERMISSIONS_ASKED] = true }
    }

    /** Only the package name: the label goes stale on a rename or language change. */
    val captureChoice: Flow<CaptureChoice> = store.data.map { preferences ->
        val apps = preferences[CAPTURE_APP]?.split(',')?.filter(String::isNotBlank)?.toSet().orEmpty()
        val source = apps.takeIf { it.isNotEmpty() && preferences[CAPTURE_SOURCE] == SOURCE_APP }?.let { CaptureSource.Apps(it) }
        CaptureChoice(source ?: CaptureSource.SystemAudio, apps)
    }

    suspend fun setCaptureSource(source: CaptureSource) {
        store.edit { preferences ->
            when (source) {
                CaptureSource.SystemAudio -> preferences[CAPTURE_SOURCE] = SOURCE_SYSTEM
                is CaptureSource.Apps -> {
                    preferences[CAPTURE_SOURCE] = SOURCE_APP
                    preferences[CAPTURE_APP] = source.packages.joinToString(",")
                }
            }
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

    /** Whether the Quick Settings tile is in the shade, as the tile last reported. */
    val tileAdded: Flow<Boolean> = deviceStore.data.map { it[TILE_ADDED] ?: false }

    suspend fun setTileAdded(added: Boolean) {
        deviceStore.edit { it[TILE_ADDED] = added }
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

    /** Missing means off. Like reconnect, zero means until stopped. */
    val keepSharing = store.data.map { it[KEEP_SHARING]?.let(ReconnectWindow::fromStored) }

    fun currentKeepSharing() = currentPreferences()[KEEP_SHARING]?.let(ReconnectWindow::fromStored)

    suspend fun setKeepSharing(duration: ReconnectWindow?) {
        store.edit {
            if (duration == null) it.remove(KEEP_SHARING) else it[KEEP_SHARING] = duration.stored
        }
    }

    val reconnectWindow: Flow<ReconnectWindow> =
        store.data.map { ReconnectWindow.fromStored(it[RECONNECT_WINDOW]) }

    suspend fun setReconnectWindow(window: ReconnectWindow) {
        store.edit { it[RECONNECT_WINDOW] = window.stored }
    }

    private fun <T : Any> Preferences.receiverValues(prefix: String, decode: (Any) -> T?): Map<String, T> =
        buildMap {
            for ((key, value) in asMap()) {
                if (!key.name.startsWith(prefix)) continue
                val decoded = decode(value) ?: continue
                put(key.name.removePrefix(prefix), decoded)
            }
        }

    val hasPlayed = store.data.map { it[HAS_PLAYED] == true }

    suspend fun markPlayed() {
        store.edit { it[HAS_PLAYED] = true }
    }

    data class HiddenSpeaker(val name: String, val udn: String?)

    val hiddenSpeakers = store.data.map { preferences ->
        preferences.receiverValues(HIDDEN_PREFIX) { value ->
            runCatching {
                val item = JSONObject(value as String)
                HiddenSpeaker(item.getString("name"), item.optString("udn").ifEmpty { null })
            }.getOrNull()
        }
    }

    suspend fun hideSpeaker(receiver: Receiver) {
        store.edit {
            it[stringPreferencesKey(HIDDEN_PREFIX + receiver.id)] = JSONObject()
                .put("name", receiver.displayName).put("udn", receiver.dlna?.udn).toString()
        }
    }

    suspend fun unhideSpeaker(id: String) {
        store.edit { it.remove(stringPreferencesKey(HIDDEN_PREFIX + id)) }
    }

    data class GroupMember(val id: String, val name: String?)

    // The first speaker sets the sample rate. Keep the order and allow any character in an id.
    val groups: Flow<Map<String, List<GroupMember>>> = store.data.map { preferences ->
        preferences.receiverValues(GROUP_PREFIX) { value ->
            runCatching {
                val members = JSONArray(value as String)
                List(members.length()) { i ->
                    // Older groups only stored ids. AirPlay service names include the speaker name.
                    val item = members.optJSONObject(i)
                    val id = item?.getString("id") ?: members.getString(i)
                    val nickname = preferences[stringPreferencesKey(NICKNAME_PREFIX + id)]
                    val name = nickname?.takeIf { it.isNotBlank() } ?: item?.getString("name")
                        ?: id.takeIf { '@' in it }?.let { Receiver.displayNameFrom(it) }
                    GroupMember(id, name)
                }
            }.getOrNull()?.takeIf { it.size >= 2 }
        }
    }

    suspend fun saveGroup(name: String, speakers: List<Receiver>) {
        val members = JSONArray()
        for (speaker in speakers) {
            members.put(JSONObject().put("id", speaker.id).put("name", speaker.displayName))
        }
        store.edit { it[stringPreferencesKey(GROUP_PREFIX + name)] = members.toString() }
    }

    suspend fun renameGroup(old: String, name: String) {
        store.edit { preferences ->
            val key = stringPreferencesKey(GROUP_PREFIX + name)
            val previous = stringPreferencesKey(GROUP_PREFIX + old)
            if (key !in preferences && previous in preferences) {
                preferences[key] = preferences.remove(previous)
            }
        }
    }

    suspend fun deleteGroup(name: String) {
        store.edit { it.remove(stringPreferencesKey(GROUP_PREFIX + name)) }
    }

    /**
     * The last level per speaker. One key per receiver: ids are mDNS names, with
     * no safe delimiter for an encoded map.
     */
    val receiverVolumes: Flow<Map<String, Int>> = store.data.map { preferences ->
        preferences.receiverValues(VOLUME_PREFIX) { it as? Int }
    }

    suspend fun setReceiverVolumes(volumes: Map<String, Int>) {
        if (volumes.isEmpty()) return
        store.edit { preferences ->
            volumes.forEach { (receiverId, level) ->
                preferences[intPreferencesKey(VOLUME_PREFIX + receiverId)] = level
            }
        }
    }

    /** The protocol chosen per receiver, for those that speak more than one; absent means AirPlay. */
    val receiverProtocols: Flow<Map<String, Protocol>> = store.data.map { preferences ->
        preferences.receiverValues(PROTOCOL_PREFIX) { Protocol.fromName(it as? String) }
    }

    suspend fun setReceiverProtocol(receiverId: String, protocol: Protocol) {
        store.edit { it[stringPreferencesKey(PROTOCOL_PREFIX + receiverId)] = protocol.name }
    }

    val receiverNicknames: Flow<Map<String, String>> = store.data.map { preferences ->
        preferences.receiverValues(NICKNAME_PREFIX) { it as? String }
    }

    /** A blank [nickname] goes back to the advertised name. */
    suspend fun setReceiverNickname(receiverId: String, nickname: String) {
        val key = stringPreferencesKey(NICKNAME_PREFIX + receiverId)
        // An explicit reset also overrides an older nickname saved under the DLNA id.
        store.edit { it[key] = nickname.trim() }
    }

    /**
     * Per-receiver trim on the DLNA lead-in, in milliseconds. Positive plays the
     * renderer later; negative earlier, to cover its own output latency.
     */
    val dlnaOffsets: Flow<Map<String, Int>> = store.data.map(::readDlnaOffsets)

    private fun readDlnaOffsets(preferences: Preferences): Map<String, Int> =
        preferences.receiverValues(DLNA_OFFSET_PREFIX) { it as? Int }

    suspend fun setDlnaOffset(receiverId: String, millis: Int) {
        store.edit { it[intPreferencesKey(DLNA_OFFSET_PREFIX + receiverId)] = millis }
    }

    fun currentTheme(): AppTheme = AppTheme.fromName(cached.value?.get(THEME))

    fun currentAppearance(): Appearance = Appearance.fromName(cached.value?.get(APPEARANCE))

    fun currentShowTechnicalDetails(): Boolean = cached.value?.get(TECHNICAL) ?: false

    fun currentScaleGroupVolume(): Boolean = cached.value?.get(SCALE_GROUP_VOLUME) ?: true

    fun currentDlnaOffsets(): Map<String, Int> = cached.value?.let(::readDlnaOffsets).orEmpty()

    fun currentTileAdded(): Boolean = deviceCached.value?.get(TILE_ADDED) ?: false

    fun currentSilenceThisPhone(): Boolean = currentPreferences()[SILENCE] ?: true

    fun currentBufferDepth(): BufferDepth = BufferDepth.fromName(currentPreferences()[BUFFER_DEPTH])

    fun currentAirPlayVersion(): AirPlayVersion =
        AirPlayVersion.fromName(currentPreferences()[AIRPLAY_VERSION])

    fun isAirPlay1Only(receiverId: String): Boolean =
        currentPreferences()[booleanPreferencesKey(AIRPLAY1_ONLY_PREFIX + receiverId)] ?: false

    fun currentDlnaOffset(receiver: Receiver): Int =
        receiver.savedValue(readDlnaOffsets(currentPreferences())) ?: 0

    private companion object {
        val SILENCE = booleanPreferencesKey("silence_this_phone")
        val TECHNICAL = booleanPreferencesKey("show_technical_details")
        val TILE_ADDED = booleanPreferencesKey("tile_added")
        val CAPTURE_EXPLAINED = booleanPreferencesKey("capture_explained")
        val PERMISSIONS_ASKED = booleanPreferencesKey("permissions_asked")
        val THEME = stringPreferencesKey("theme")
        val APPEARANCE = stringPreferencesKey("appearance")
        val BUFFER_DEPTH = stringPreferencesKey("buffer_depth")
        val KEEP_SHARING = longPreferencesKey("keep_sharing_seconds")
        val RECONNECT_WINDOW = longPreferencesKey("reconnect_window_seconds")
        val SCALE_GROUP_VOLUME = booleanPreferencesKey("scale_group_volume")
        val CAPTURE_SOURCE = stringPreferencesKey("capture_source")
        val CAPTURE_APP = stringPreferencesKey("capture_app")
        val AIRPLAY_VERSION = stringPreferencesKey("airplay_version")
        val HAS_PLAYED = booleanPreferencesKey("has_played")
        const val HIDDEN_PREFIX = "hidden_speaker."
        const val GROUP_PREFIX = "speaker_group."
        const val VOLUME_PREFIX = "receiver_volume."
        const val PROTOCOL_PREFIX = "receiver_protocol."
        const val NICKNAME_PREFIX = "receiver_nickname."
        const val DLNA_OFFSET_PREFIX = "dlna_offset."
        const val AIRPLAY1_ONLY_PREFIX = "airplay1_only."
        const val SOURCE_SYSTEM = "system"
        const val SOURCE_APP = "app"
    }
}
