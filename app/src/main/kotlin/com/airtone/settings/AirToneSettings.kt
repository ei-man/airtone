package com.airtone.settings

import android.content.Context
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
import com.airtone.model.AudioCodec
import com.airtone.model.BufferDepth
import com.airtone.model.Protocol
import com.airtone.model.ReconnectWindow
import com.airtone.ui.theme.ThemeColor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "airtone")

/**
 * Persisted user settings.
 *
 * Each setting is exposed twice: as a [Flow] for the UI to observe, and as a
 * blocking read for the streaming path, which runs on plain threads rather than
 * coroutines and needs an answer at the moment it connects.
 */
class AirToneSettings(context: Context) {

    private val store = context.applicationContext.dataStore

    /**
     * Whether to mute this phone's own music output while streaming.
     *
     * On by default: hearing the same audio from the phone and the receiver a
     * fraction of a second apart is worse than either alone, and it is what a
     * user expects "streaming to the speaker" to mean.
     */
    val silenceThisPhone: Flow<Boolean> = store.data.map { it[SILENCE] ?: true }

    suspend fun setSilenceThisPhone(enabled: Boolean) {
        store.edit { it[SILENCE] = enabled }
    }

    /**
     * The accent colour, from the fixed set in [ThemeColor].
     *
     * Stored by enum name rather than as a packed colour so the palettes can be
     * regenerated or retuned without a saved preference turning into a colour
     * nobody chose.
     */
    val themeColor: Flow<ThemeColor> = store.data.map { ThemeColor.fromName(it[THEME_COLOR]) }

    suspend fun setThemeColor(color: ThemeColor) {
        store.edit { it[THEME_COLOR] = color.name }
    }

    /**
     * Whether the user has been through the screen-capture explanation.
     *
     * Shown once, not every session. Android 14 requires fresh capture consent
     * for *every* session, so the system's alarming dialog is unavoidable each
     * time; repeating a full explanation beside it would become something to
     * dismiss without reading.
     */
    val captureExplained: Flow<Boolean> = store.data.map { it[CAPTURE_EXPLAINED] ?: false }

    suspend fun setCaptureExplained(explained: Boolean) {
        store.edit { it[CAPTURE_EXPLAINED] = explained }
    }

    /**
     * Only the package name is kept: the label is the launcher's to change and
     * would go stale on a rename or a change of phone language.
     */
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
     * Whether to show the protocol-level detail: codec and buffer figures, the
     * capability inspector, the live stats view, the format and buffer
     * overrides, and the protocol log.
     *
     * **Off by default, and that is the point.** Most people streaming their
     * phone to a speaker do not need to know which lossless codec was
     * negotiated or how many milliseconds of buffer are being held; showing it
     * makes a working app look like a diagnostic tool. None of it is deleted —
     * this project cannot be debugged without it — it is just not the first
     * thing a new user meets.
     */
    val showTechnicalDetails: Flow<Boolean> = store.data.map { it[TECHNICAL] ?: false }

    suspend fun setShowTechnicalDetails(enabled: Boolean) {
        store.edit { it[TECHNICAL] = enabled }
    }

    /**
     * Whether the group volume slider moves the speakers by a delta from their
     * mean, keeping the balance between them, or writes one level to all.
     */
    val scaleGroupVolume: Flow<Boolean> = store.data.map { it[SCALE_GROUP_VOLUME] ?: true }

    suspend fun setScaleGroupVolume(scale: Boolean) {
        store.edit { it[SCALE_GROUP_VOLUME] = scale }
    }

    /**
     * Forces a codec instead of following what the receiver advertises. Null —
     * the default — means automatic.
     *
     * This exists because a receiver's advertised formats are a claim, not a
     * promise: the target hardware advertises PCM and then plays nothing when
     * sent it. Automatic already prefers ALAC for that reason; the override is
     * for testing the other path deliberately.
     */
    val codecOverride: Flow<AudioCodec?> = store.data.map { preferences ->
        preferences[CODEC]?.let { name -> AudioCodec.entries.firstOrNull { it.name == name } }
    }

    suspend fun setCodecOverride(codec: AudioCodec?) {
        store.edit { preferences ->
            if (codec == null) preferences.remove(CODEC) else preferences[CODEC] = codec.name
        }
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

    /**
     * A receiver whose AirPlay 2 handshake failed where AirPlay 1 then worked --
     * most likely one that insists on PTP timing. Remembered so Automatic stops
     * paying for the failed attempt on every connect.
     */
    fun airPlay1OnlyFor(receiverId: String): Flow<Boolean> =
        store.data.map { it[booleanPreferencesKey(AIRPLAY1_ONLY_PREFIX + receiverId)] ?: false }

    suspend fun setAirPlay1Only(receiverId: String) {
        store.edit { it[booleanPreferencesKey(AIRPLAY1_ONLY_PREFIX + receiverId)] = true }
    }

    /**
     * How far ahead of the receiver's playback point to run.
     *
     * Automatic by default, which takes the depth the receiver asks for at
     * RECORD. An explicit value can only lower it — see [BufferDepth].
     */
    val bufferDepth: Flow<BufferDepth> = store.data.map { BufferDepth.fromName(it[BUFFER_DEPTH]) }

    suspend fun setBufferDepth(depth: BufferDepth) {
        store.edit { it[BUFFER_DEPTH] = depth.name }
    }

    /** How long a receiver that dropped off is retried before it is given up on. */
    val reconnectWindow: Flow<ReconnectWindow> =
        store.data.map { ReconnectWindow.fromStored(it[RECONNECT_WINDOW]) }

    suspend fun setReconnectWindow(window: ReconnectWindow) {
        store.edit { it[RECONNECT_WINDOW] = window.stored }
    }

    /**
     * Whether to raise the Wi-Fi lock to low-latency mode when the link starts
     * losing packets.
     *
     * On by default: a dropout is the failure this project is built to avoid,
     * and the escalation is temporary and measured. Off pins the radio at the
     * cheaper setting for anyone who would rather have the battery.
     */
    val adaptiveWifiLock: Flow<Boolean> = store.data.map { it[ADAPTIVE_WIFI] ?: true }

    suspend fun setAdaptiveWifiLock(enabled: Boolean) {
        store.edit { it[ADAPTIVE_WIFI] = enabled }
    }

    /**
     * The level last set on each speaker, keyed by [com.airtone.model.Receiver.id].
     *
     * One preference key per receiver rather than one encoded map: ids are mDNS
     * service names and carry `@`, spaces and whatever else the owner typed, so
     * there is no delimiter an encoded form could be trusted with.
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

    /**
     * Whether this receiver has been observed to close its RTSP control channel
     * shortly after a successful handshake while its audio keeps playing.
     *
     * Some receivers -- a Denon AVC-X3800H among them -- do not hold the RTSP
     * connection open during streaming: they drop it within a couple of seconds
     * of RECORD and never service it again, though the audio (carried on
     * separate UDP ports) plays on untouched. A session that treats that as a
     * link failure tears itself down and rebuilds on a timer, which is a
     * needless audio gap every couple of minutes for a stream that was fine.
     *
     * Learning it costs one such cycle; persisting it here means the next
     * session to the same receiver -- including after a restart -- rides out
     * the silence from the first packet and never drops. Keyed by receiver id,
     * like the volume and protocol above.
     */
    fun controlSilenceToleratedFor(receiverId: String): Flow<Boolean> =
        store.data.map { it[booleanPreferencesKey(TOLERATE_SILENCE_PREFIX + receiverId)] ?: false }

    suspend fun setControlSilenceTolerated(receiverId: String, tolerated: Boolean) {
        store.edit { it[booleanPreferencesKey(TOLERATE_SILENCE_PREFIX + receiverId)] = tolerated }
    }

    /**
     * Reads a setting from a non-coroutine thread.
     *
     * Only for the audio/streaming path, which is plain threads by design. Never
     * call this from the main thread: the first read touches disk.
     */
    fun <T> blockingRead(setting: Flow<T>): T = runBlocking { setting.first() }

    private companion object {
        val SILENCE = booleanPreferencesKey("silence_this_phone")
        val CODEC = stringPreferencesKey("codec_override")
        val TECHNICAL = booleanPreferencesKey("show_technical_details")
        val CAPTURE_EXPLAINED = booleanPreferencesKey("capture_explained")
        val THEME_COLOR = stringPreferencesKey("theme_color")
        val BUFFER_DEPTH = stringPreferencesKey("buffer_depth")
        val ADAPTIVE_WIFI = booleanPreferencesKey("adaptive_wifi_lock")
        val RECONNECT_WINDOW = longPreferencesKey("reconnect_window_seconds")
        val SCALE_GROUP_VOLUME = booleanPreferencesKey("scale_group_volume")
        val CAPTURE_SOURCE = stringPreferencesKey("capture_source")
        val CAPTURE_APP = stringPreferencesKey("capture_app")
        val AIRPLAY_VERSION = stringPreferencesKey("airplay_version")
        const val VOLUME_PREFIX = "receiver_volume."
        const val PROTOCOL_PREFIX = "receiver_protocol."
        const val DLNA_OFFSET_PREFIX = "dlna_offset."
        const val TOLERATE_SILENCE_PREFIX = "tolerate_control_silence."
        const val AIRPLAY1_ONLY_PREFIX = "airplay1_only."
        const val SOURCE_SYSTEM = "system"
        const val SOURCE_APP = "app"
    }
}
