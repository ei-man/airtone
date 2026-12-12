package com.airtone.streaming

import androidx.test.core.app.ApplicationProvider
import com.airtone.model.AirPlayVolume
import com.airtone.model.Capabilities
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.settings.AirToneSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Levels survive a restart, and a session opens at what the slider shows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RememberedVolumeTest {

    private val settings = AirToneSettings(ApplicationProvider.getApplicationContext())

    private fun controller() =
        StreamingController(ApplicationProvider.getApplicationContext()).also { controller ->
            controller.persistVolume = { id, level ->
                runBlocking { settings.setReceiverVolumes(mapOf(id to level)) }
            }
        }

    private fun saved() = runBlocking { settings.receiverVolumes.first() }

    @Test
    fun `a merged speaker keeps its DLNA level until given its own level`() {
        val endpoint = DlnaEndpoint("uuid:room", "http://room/desc", "http://room/av", null, null, null)
        val speaker = Receiver("id@Room", "Room", "127.0.0.1", 7000, Capabilities(), dlna = endpoint)
        val active = SessionState.Active(listOf(ReceiverStatus(speaker, ReceiverStatus.Stage.Streaming)), 88200, 44100)
        val controller = controller()
        controller.seedVolumes(mapOf(endpoint.udn to 15))
        controller.update(active)
        assertEquals(15, StreamingController.groupLevel(active, controller.volumeLevels.value))
        controller.moveGroup(2)
        assertEquals(17, controller.levelFor(speaker))
        assertEquals(15, controller.volumeLevels.value[endpoint.udn])
    }

    @Test
    fun `a level set with nothing playing outlives the controller`() {
        controller().setVolume(GYM, 72)

        // Stands in for the next launch: a new controller, seeded from disk.
        val next = controller().also { it.seedVolumes(saved()) }

        assertEquals(72, next.volumeLevels.value[GYM])
        assertEquals(72, next.levelFor(gym))
    }

    @Test
    fun `each speaker keeps its own level`() {
        val controller = controller()
        controller.setVolume(GYM, 20)
        controller.setVolume(KITCHEN, 90)

        assertEquals(mapOf(GYM to 20, KITCHEN to 90), saved())
    }

    /** Ids are mDNS names; the store must not mangle the punctuation in them. */
    @Test
    fun `an id with a dot and a space round-trips`() {
        val awkward = "000E58A1B2C3@Sonos One. Gym"
        controller().setVolume(awkward, 44)

        assertEquals(44, saved()[awkward])
    }

    /** What the volume keys and the system panel move goes through here. */
    @Test
    fun `a level moved by the volume keys is remembered too`() {
        val controller = controller()
        controller.setVolume(GYM, 50)
        controller.update(
            SessionState.Active(listOf(ReceiverStatus(gym, ReceiverStatus.Stage.Streaming)), 88_000, 44_100),
        )

        controller.moveGroup(+5)

        assertEquals(55, saved()[GYM])
    }

    @Test
    fun `seeding never overwrites a slider moved during the disk read`() {
        val controller = controller()
        controller.setVolume(GYM, 10)

        controller.seedVolumes(mapOf(GYM to 99, KITCHEN to 60))

        assertEquals(10, controller.volumeLevels.value[GYM])
        assertEquals(60, controller.volumeLevels.value[KITCHEN])
    }

    /** One default, so the slider cannot show a level the handshake ignores. */
    @Test
    fun `a speaker never streamed to opens at the level its slider shows`() {
        assertEquals(AirPlayVolume.DEFAULT_LEVEL, controller().levelFor(gym.copy(id = "020000000001@Never Seen")))
    }
}

private const val GYM = "000E58A1B2C3@Gym"

private val gym = Receiver(GYM, "Gym", "192.168.1.20", 7000, Capabilities())
private const val KITCHEN = "020000000001@Kitchen"
