package com.airtone.streaming

import android.app.Activity
import android.content.Intent
import android.content.ContextWrapper
import com.airtone.capture.InstalledApps
import androidx.test.core.app.ApplicationProvider
import com.airtone.AirToneApplication
import com.airtone.capture.CaptureSession
import com.airtone.capture.CaptureSource
import com.airtone.model.Capabilities
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.SessionState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StreamingStartTest {
    private val app = ApplicationProvider.getApplicationContext<AirToneApplication>().container
    private val controller = app.streaming
    private val speaker = Receiver("room", "Room", "127.0.0.1", 7000, Capabilities())

    @Test
    fun `reopening the picker while its first scan is cancelled still loads the app list`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<AirToneApplication>()
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val slow = object : ContextWrapper(context) {
            override fun getApplicationContext(): android.content.Context {
                started.countDown()
                finish.await(3, TimeUnit.SECONDS)
                return context
            }
        }
        val first = launch(Dispatchers.Default) { InstalledApps.refresh(slow) }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        first.cancel()
        val second = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { InstalledApps.refresh(context) }
        finish.countDown()
        second.join()
        assertTrue(InstalledApps.apps.value != null)
    }

    @Test
    fun `cancelling a queued start cannot send a stop to its replacement`() {
        val context = ApplicationProvider.getApplicationContext<AirToneApplication>()
        val android = org.robolectric.Shadows.shadowOf(context)
        controller.start(listOf(speaker), Activity.RESULT_OK, Intent(), CaptureSource.SystemAudio)
        controller.remove(speaker.id)
        controller.start(listOf(speaker.copy(id = "next")), Activity.RESULT_OK, Intent(), CaptureSource.SystemAudio)
        val actions = generateSequence { android.nextStartedService }.map { it.action }.toList()
        assertTrue("Unexpected stop in $actions", StreamingService.ACTION_STOP !in actions)
        assertTrue(StreamingService.ACTION_START in actions)
    }

    @Test
    fun `speaker controls update the list while waiting for capture to start`() {
        val kitchen = speaker.copy(id = "kitchen", name = "Kitchen")
        fun connecting() = controller.state.value.activeReceivers.map { it.receiver }

        controller.start(listOf(speaker), Activity.RESULT_OK, Intent(), CaptureSource.SystemAudio)
        controller.addReceiver(kitchen)
        controller.addReceiver(kitchen)
        assertEquals(listOf(speaker, kitchen), connecting())

        controller.moveTo(kitchen)
        assertEquals(listOf(kitchen), connecting())

        controller.remove(kitchen.id)
        assertEquals(SessionState.Idle, controller.state.value)
    }

    @Test
    fun `a failed live switch keeps the previous source on the speaker display`() {
        val context = ApplicationProvider.getApplicationContext<AirToneApplication>()
        val capture = CaptureSession(context, CaptureSource.Apps(setOf(context.packageName))) { _, _ ->
            throw IllegalStateException("Recording unavailable")
        }
        val original = capture.title
        assertTrue(original != CaptureSource.ALL_AUDIO_LABEL)
        assertNull(capture.startReplacement(CaptureSource.SystemAudio))
        assertEquals(original, capture.title)
    }

    @Test
    fun `a missing source cannot replace the selection while starting`() = runBlocking {
        app.selectCaptureSource(CaptureSource.SystemAudio)
        controller.start(listOf(speaker), Activity.RESULT_OK, Intent(), CaptureSource.SystemAudio)
        assertTrue(controller.state.value.isActive)
        app.selectCaptureSource(CaptureSource.Apps(setOf("missing.player")))
        assertEquals(CaptureSource.SystemAudio, app.settings.captureChoice.first().source)
    }

    @Test
    fun `a late failure from a stopped session leaves the new speaker connecting`() {
        controller.start(listOf(speaker), Activity.RESULT_OK, Intent(), CaptureSource.SystemAudio)
        controller.update(SessionState.Failed(null, Stage.Failed("Old session ended")))
        assertEquals(Stage.Connecting, controller.state.value.statusFor(speaker)?.stage)
    }
}
