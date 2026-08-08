package com.airtone.streaming

import androidx.test.core.app.ApplicationProvider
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
 * The arithmetic behind the Same/Different toggle.
 *
 * Needs Robolectric only for the [android.content.Context] the controller
 * writes its volume intents through; none of what is asserted here touches the
 * platform. Worth a test rather than a listen: a spread that comes back one
 * step out is inaudible on the speakers and obvious in an assertion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupVolumeSpreadTest {

    private val controller = StreamingController(ApplicationProvider.getApplicationContext())

    private fun playing(vararg levels: Pair<Receiver, Int>) {
        controller.update(
            SessionState.Active(
                receivers = levels.map {
                    ReceiverStatus(it.first, ReceiverStatus.Stage.Streaming, AudioCodec.ALAC)
                },
                bufferFrames = 88000,
                sampleRate = 44100,
            ),
        )
        controller.reportVolumes(levels.associate { it.first.id to it.second })
    }

    private fun levels() = controller.volumeLevels.value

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
}

private fun receiver(name: String) = Receiver(
    id = "%012X@%s".format(name.hashCode().toLong() and 0xFFFFFFFFL, name),
    displayName = name,
    host = "192.168.2.%d".format(20 + name.length),
    port = 7000,
    capabilities = Capabilities(
        codecs = setOf(AudioCodec.ALAC),
        encryptionTypes = setOf(EncryptionType.NONE),
        sampleRate = 44100,
        requiresPassword = false,
        model = "One",
    ),
    lastSeenAtMillis = 0L,
)

private val GYM = receiver("Gym")
private val KITCHEN = receiver("Kitchen")
private val LIVING_ROOM = receiver("Living Room")
