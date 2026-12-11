package com.airtone.streaming

import androidx.test.core.app.ApplicationProvider
import com.airtone.model.AirPlayVolume
import com.airtone.model.AudioCodec
import com.airtone.model.Capabilities
import com.airtone.model.EncryptionType
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The arithmetic behind the Equal/Relative toggle: a spread one step out is
 * inaudible but obvious here. Robolectric only for the Context.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupVolumeSpreadTest {

    private val controller = StreamingController(ApplicationProvider.getApplicationContext())

    private fun playing(vararg levels: Pair<Receiver, Int>) {
        controller.update(
            SessionState.Active(
                receivers = levels.map {
                    ReceiverStatus(it.first, ReceiverStatus.Stage.Streaming)
                },
                bufferFrames = 88000,
                sampleRate = 44100,
            ),
        )
        levels.forEach { (receiver, level) -> controller.setVolume(receiver.id, level) }
    }

    private fun levels() = controller.volumeLevels.value

    @Test
    fun `a new session never restores an old balance`() {
        playing(GYM to 20, KITCHEN to 40)
        controller.setGroupVolumeSpread(scale = false)
        controller.update(SessionState.Idle)
        playing(GYM to 30, KITCHEN to 30)
        controller.setGroupVolumeSpread(scale = true)
        assertEquals(30, levels()[GYM.id])
        assertEquals(30, levels()[KITCHEN.id])
    }

    @Test
    fun `same flattens every speaker onto the mean`() {
        playing(GYM to 30, KITCHEN to 50, LIVING_ROOM to 70)

        controller.setGroupVolumeSpread(scale = false)

        assertEquals(50, levels()[GYM.id])
        assertEquals(50, levels()[KITCHEN.id])
        assertEquals(50, levels()[LIVING_ROOM.id])
    }

    @Test
    fun `different puts back exactly what same replaced`() {
        playing(GYM to 30, KITCHEN to 50, LIVING_ROOM to 70)

        controller.setGroupVolumeSpread(scale = false)
        controller.setGroupVolumeSpread(scale = true)

        assertEquals(30, levels()[GYM.id])
        assertEquals(50, levels()[KITCHEN.id])
        assertEquals(70, levels()[LIVING_ROOM.id])
    }

    /** The reason offsets are remembered and not levels. */
    @Test
    fun `different restores the spread around wherever the group has moved to`() {
        playing(GYM to 30, KITCHEN to 50, LIVING_ROOM to 70)

        controller.setGroupVolumeSpread(scale = false)
        controller.setGroupVolume(level = 80, scale = false)
        controller.setGroupVolumeSpread(scale = true)

        assertEquals(60, levels()[GYM.id])
        assertEquals(80, levels()[KITCHEN.id])
        assertEquals(100, levels()[LIVING_ROOM.id])
    }

    @Test
    fun `different with nothing remembered leaves the speakers alone`() {
        playing(GYM to 30, KITCHEN to 50)

        controller.setGroupVolumeSpread(scale = true)

        assertEquals(30, levels()[GYM.id])
        assertEquals(50, levels()[KITCHEN.id])
    }

    @Test
    fun `a speaker that joined after the flattening is not moved by the undo`() {
        playing(GYM to 30, KITCHEN to 50)
        controller.setGroupVolumeSpread(scale = false)

        playing(GYM to 40, KITCHEN to 40, LIVING_ROOM to 90)
        controller.setGroupVolumeSpread(scale = true)

        // Mean of 40/40/90 is 57, and the two remembered offsets are ±10.
        assertEquals(47, levels()[GYM.id])
        assertEquals(67, levels()[KITCHEN.id])
        assertEquals(90, levels()[LIVING_ROOM.id])
    }

    @Test
    fun `an empty group is left alone`() {
        controller.update(SessionState.Idle)

        controller.setGroupVolumeSpread(scale = false)

        assertEquals(emptyMap<String, Int>(), levels())
    }

    @Test
    fun `untouched speakers count at default level in group level and relative moves`() {
        controller.update(
            SessionState.Active(
                receivers = listOf(
                    ReceiverStatus(GYM, ReceiverStatus.Stage.Streaming),
                    ReceiverStatus(KITCHEN, ReceiverStatus.Stage.Streaming),
                ),
                bufferFrames = 88_000,
                sampleRate = 44_100,
            ),
        )
        controller.setVolume(GYM.id, 80)
        // KITCHEN has never been touched, so it stands at AirPlayVolume.DEFAULT_LEVEL (20).
        val expectedMean = (80 + AirPlayVolume.DEFAULT_LEVEL) / 2
        assertEquals(expectedMean, StreamingController.groupLevel(controller.state.value, levels()))

        controller.setGroupVolume(expectedMean - 2, scale = true)

        assertEquals(78, controller.levelFor(GYM.id))
        assertEquals(AirPlayVolume.DEFAULT_LEVEL - 2, controller.levelFor(KITCHEN.id))
    }

    @Test
    fun `dragging one speaker out of same level clears remembered spread`() {
        playing(GYM to 30, KITCHEN to 50)
        controller.setGroupVolumeSpread(scale = false) // both at 40; offsets ±10 saved
        val broke = controller.setVolumeFromSlider(GYM.id, 70, scaleVolume = false)

        assertEquals(true, broke)
        controller.setGroupVolumeSpread(scale = true)
        assertEquals(70, levels()[GYM.id])
        assertEquals(40, levels()[KITCHEN.id])
    }
}

private fun receiver(name: String) = Receiver(
    id = "%012X@%s".format(name.hashCode().toLong() and 0xFFFFFFFFL, name),
    name = name,
    host = "192.168.2.%d".format(20 + name.length),
    port = 7000,
    capabilities = Capabilities(
        codecs = setOf(AudioCodec.ALAC),
        encryptionTypes = setOf(EncryptionType.NONE),
        sampleRate = 44100,
        requiresPassword = false,
        model = "One",
    ),
)

private val GYM = receiver("Gym")
private val KITCHEN = receiver("Kitchen")
private val LIVING_ROOM = receiver("Living Room")
