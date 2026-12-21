package inc.`fun`.joyride

import inc.`fun`.joyride.skydive.SkydiveLink
import inc.`fun`.joyride.skydive.eventKinds
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.RTCStats

class SkydiveLinkTest {
    private val log = mutableListOf<String>()
    private val notices = mutableListOf<Boolean>()
    private val link = SkydiveLink(log::add, notices::add)
    private var second = 0

    private fun tick(bps: Double, loss: Double = 0.0, energy: Double = 0.0) {
        second++
        link.update(listOf(
            RTCStats(0, "candidate-pair", "a", mapOf("state" to "waiting")),
            RTCStats(0, "candidate-pair", "b", mapOf("availableOutgoingBitrate" to bps, "currentRoundTripTime" to 0.02)),
            RTCStats(0, "remote-inbound-rtp", "v", mapOf("kind" to "video", "fractionLost" to 0.9)),
            RTCStats(0, "remote-inbound-rtp", "w", mapOf("kind" to "audio", "fractionLost" to loss)),
            RTCStats(0, "media-source", "m", mapOf("kind" to "audio", "totalAudioEnergy" to energy,
                "totalSamplesDuration" to second.toDouble()))))
    }

    @Test fun reportsACollapseOnceAndItsRecoveryOnce() {
        repeat(10) { tick(4_000_000.0) }
        tick(30_000.0)
        assertTrue("one bad second is not a collapse", notices.isEmpty())
        repeat(20) { tick(30_000.0) }
        assertEquals(listOf(true), notices)
        repeat(4) { tick(4_000_000.0) }
        tick(30_000.0)
        repeat(4) { tick(4_000_000.0) }
        assertEquals("a brief recovery is not a recovery", listOf(true), notices)
        tick(4_000_000.0)
        assertEquals(listOf(true, false), notices)
    }

    @Test fun lostVoiceIsWeakEvenWithBandwidthButLostPicturesAreNot() {
        repeat(5) { tick(4_000_000.0) }
        assertTrue(notices.isEmpty())
        repeat(2) { tick(4_000_000.0, loss = 0.3) }
        assertEquals(listOf(true), notices)
    }

    @Test fun logsTheLoudestSecondAndNothingWithoutStatistics() {
        link.update(emptyList())
        assertTrue(notices.isEmpty())
        tick(4_000_000.0, energy = 0.0)
        tick(4_000_000.0, energy = 0.01)
        repeat(2) { tick(4_000_000.0, energy = 0.01) }
        assertEquals("Connection ok: 4000 kbps, 20 ms, voice lost 0%, microphone -20 dB", log.single())
    }

    @Test fun eventLogNeverIncludesWords() {
        assertEquals("computer.commands, computer.label", eventKinds("""{"type":"computer.commands","updates":[
            {"command":{"type":"computer.label","text":"secret \"type\":\"words\""}},{"command":{"type":"computer.label"}}]}"""))
    }
}
