package inc.`fun`.joyride

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.skydive.PhoneLink
import inc.`fun`.joyride.skydive.PhoneServer
import inc.`fun`.joyride.skydive.turnControlsOn
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Finds this device's own phone server on its network. Turns Couchdive Controls on. */
class PhoneFindTest {
    private val context = turnControlsOn()

    @Before fun open() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { context.openToPhones(true) }
        SystemClock.sleep(1_000)
    }

    @Test fun findsOnlyThePairedTvAfterItsAddressChanged() {
        val secret = PhoneServer.secret(context)
        val moved = PhoneTv.of("TV", "10.255.255.1", "2000", secret)!!
        val found = moved.find(context)
        assertEquals(PairingPage.address(context)!!.hostAddress, found?.address?.hostAddress)
        assertEquals(PhoneLink.PORT, found!!.port)
        assertEquals("the TV said its name", PhoneServer.tvName(context), PhoneTv.of("TV", found.address.hostAddress, "${found.port}", secret)!!.also { it.connect().close() }.name)
        assertNull("another TV", PhoneTv.of("TV", "10.255.255.1", "2000", ByteArray(PhoneLink.SECRET))!!.find(context))
    }
}
