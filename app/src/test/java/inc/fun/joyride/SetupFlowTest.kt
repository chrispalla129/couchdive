package inc.`fun`.joyride

import inc.`fun`.joyride.SpeechMeter.State.*
import org.junit.Assert.assertEquals
import org.junit.Test

class SetupFlowTest {
    @Test fun setupOnlyAsksWhatThisDeviceNeeds() {
        val phone = listOf(Page.SIGN_IN, Page.ACCESS)
        assertEquals(phone, setupPages(tv = false, checked = false, keys = true))
        assertEquals(phone + Page.MICROPHONE + Page.BUTTON + Page.VIDEO, setupPages(tv = true, checked = false, keys = false))
        assertEquals("Android 11 and 12 need help pressing buttons", Page.KEYS, setupPages(tv = true, checked = false, keys = true)[2])
        assertEquals("a new sign-in doesn't repeat the hardware checks", phone, setupPages(tv = true, checked = true, keys = true))
    }

    @Test fun hearsSpeechButNotSteadyNoiseOrAClick() {
        val meter = SpeechMeter()
        repeat(50) { assertEquals(LISTENING, meter.add(-50.0 + it % 5)) }
        repeat(2) { meter.add(-20.0) }
        assertEquals("a click is too short to be speech", LISTENING, meter.add(-50.0))
        repeat(3) { meter.add(-25.0) }
        assertEquals(HEARD, meter.state)
        repeat(30) { meter.add(null) }
        assertEquals("pausing doesn't undo it", HEARD, meter.state)
    }

    @Test fun noticesAMicrophoneThatIsSwitchedOffAndBackOn() {
        val meter = SpeechMeter()
        repeat(19) { assertEquals(LISTENING, meter.add(null)) }
        assertEquals(SILENT, meter.add(null))
        assertEquals(LISTENING, meter.add(-55.0))
    }
}
