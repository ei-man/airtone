package com.airtone.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.airtone.model.AudioCodec
import com.airtone.model.BufferDepth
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
     * How far ahead of the receiver's playback point to run.
     *
     * Automatic by default, which takes the depth the receiver asks for at
     * RECORD. An explicit value can only lower it — see [BufferDepth].
     */
    val bufferDepth: Flow<BufferDepth> = store.data.map { BufferDepth.fromName(it[BUFFER_DEPTH]) }

    suspend fun setBufferDepth(depth: BufferDepth) {
        store.edit { it[BUFFER_DEPTH] = depth.name }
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
     * Reads a setting from a non-coroutine thread.
     *
     * Only for the audio/streaming path, which is plain threads by design. Never
     * call this from the main thread: the first read touches disk.
     */
    fun <T> blockingRead(setting: Flow<T>): T = runBlocking { setting.first() }

    private companion object {
        val SILENCE = booleanPreferencesKey("silence_this_phone")
        val CODEC = stringPreferencesKey("codec_override")
        val BUFFER_DEPTH = stringPreferencesKey("buffer_depth")
        val ADAPTIVE_WIFI = booleanPreferencesKey("adaptive_wifi_lock")
    }
}
