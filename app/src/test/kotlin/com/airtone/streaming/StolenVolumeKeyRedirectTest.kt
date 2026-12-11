package com.airtone.streaming

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Looper
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StolenVolumeKeyRedirectTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio: AudioManager = context.getSystemService(AudioManager::class.java)
    private val power: PowerManager = context.getSystemService(PowerManager::class.java)

    private val forwarded = mutableListOf<Int>()
    private var reasserts = 0
    private var activeRedirect: StolenVolumeKeyRedirect? = null

    @After
    fun tearDown() {
        activeRedirect?.stop()
    }

    private fun redirect(screenOn: Boolean = false, screenOnToo: Boolean = false): StolenVolumeKeyRedirect {
        shadowOf(power).turnScreenOn(screenOn)
        return StolenVolumeKeyRedirect(
            context = context,
            screenOnToo = { screenOnToo },
            forward = { forwarded += it },
            reassert = { reasserts++ },
            log = {},
        ).also { activeRedirect = it }
    }

    private fun sendBroadcast(intent: Intent) {
        context.sendBroadcast(intent.setPackage(context.packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun volumeBroadcast(value: Int): Intent = Intent("android.media.VOLUME_CHANGED_ACTION")
        .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC)
        .putExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", value)

    private fun muteBroadcast(muted: Boolean): Intent = Intent("android.media.STREAM_MUTE_CHANGED_ACTION")
        .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC)
        .putExtra("android.media.EXTRA_STREAM_VOLUME_MUTED", muted)

    @Test
    fun `mutes an audible phone and restores its level when stopped`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 6, 0)
        val redirect = redirect(screenOn = true, screenOnToo = false)

        redirect.start()
        redirect.setSilencing(true)

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))

        redirect.stop()

        assertFalse(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(6, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `keeps a phone that started at zero silent on stop while parking off the rail during playback`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        val redirect = redirect(screenOn = false)

        redirect.start()
        redirect.setSilencing(true)

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(1, audio.getStreamVolume(AudioManager.STREAM_MUSIC))

        // Pressing volume down from 1 reaches 0: still forwarded and re-parked at 1.
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        sendBroadcast(volumeBroadcast(0))

        assertEquals(listOf(-1), forwarded)
        assertEquals(1, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))

        redirect.stop()

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `keeps a pre-muted phone muted on stop`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 6, 0)
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        val redirect = redirect(screenOn = false)

        redirect.start()
        redirect.setSilencing(true)
        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))

        redirect.stop()

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `parks off max volume while muted and restores max unmuted on stop`() {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
        val redirect = redirect(screenOn = false)

        redirect.start()
        redirect.setSilencing(true)

        assertEquals(max - 1, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))

        redirect.stop()

        assertFalse(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(max, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `same-step unmute from stolen volume key re-mutes and forwards once regardless of broadcast order`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 6, 0)
        val redirect = redirect(screenOn = true, screenOnToo = true)
        redirect.start()
        redirect.setSilencing(true)

        // Ordering 1: STREAM_MUTE_CHANGED_ACTION arrives before VOLUME_CHANGED_ACTION at the same index.
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        sendBroadcast(muteBroadcast(muted = false))
        sendBroadcast(volumeBroadcast(6))

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(6, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertEquals(listOf(1), forwarded)
        assertEquals(1, reasserts)

        // Ordering 2: VOLUME_CHANGED_ACTION arrives before STREAM_MUTE_CHANGED_ACTION at the same index.
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        sendBroadcast(volumeBroadcast(6))
        sendBroadcast(muteBroadcast(muted = false))

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(6, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertEquals(listOf(1, 1), forwarded)
        assertEquals(2, reasserts)
    }

    @Test
    fun `toggling setting off mid-stream unmutes and toggling back on re-mutes`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 8, 0)
        val redirect = redirect(screenOn = true, screenOnToo = true)
        redirect.start()
        redirect.setSilencing(true)
        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))

        redirect.setSilencing(false)
        assertFalse(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(8, audio.getStreamVolume(AudioManager.STREAM_MUSIC))

        redirect.setSilencing(true)
        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun `pre-muted stream stays at zero without parking off rail and remains muted on stop`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        val redirect = redirect(screenOn = false)

        redirect.start()
        redirect.setSilencing(true)

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC))

        redirect.stop()

        assertTrue(audio.isStreamMute(AudioManager.STREAM_MUSIC))
        assertEquals(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }
}
