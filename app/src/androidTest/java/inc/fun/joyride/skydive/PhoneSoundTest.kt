package inc.`fun`.joyride.skydive

import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/** A phone's sound reaches WebRTC at the right speed, without this device's microphone. */
class PhoneSoundTest {
    @Test fun replacesTheMicrophone(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val audio = PhoneAudio()
        val device = JavaAudioDeviceModule.builder(context)
            .setAudioBufferCallback { buffer, _, channels, _, _, at -> audio.fill(buffer, channels); at }
            .createAudioDeviceModule()
        device.setAudioRecordEnabled(false)
        val factory = PeerConnectionFactory.builder().setAudioDeviceModule(device).createPeerConnectionFactory()
        val near = PeerEvents()
        val far = PeerEvents()
        val config = PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val a = factory.createPeerConnection(config, near)!!
        val b = factory.createPeerConnection(config, far)!!
        listOf(a, b).forEach { it.setAudioPlayout(false); it.setAudioRecording(false) }
        val source = factory.createAudioSource(MediaConstraints().apply {
            // They take a steady tone for noise.
            for (filter in listOf("googNoiseSuppression", "googAutoGainControl", "googEchoCancellation", "googHighpassFilter"))
                mandatory.add(MediaConstraints.KeyValuePair(filter, "false"))
        })
        val track = factory.createAudioTrack("mic", source)
        a.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
        try {
            withTimeout(8_000) {
                val offer = Description().also { a.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { a.setLocalDescription(it, offer) }.await()
                near.gathered.await()
                Description().also { b.setRemoteDescription(it, a.localDescription) }.await()
                val answer = Description().also { b.createAnswer(it, MediaConstraints()) }.await()!!
                Description().also { b.setLocalDescription(it, answer) }.await()
                far.gathered.await()
                Description().also { a.setRemoteDescription(it, b.localDescription) }.await()
                a.setAudioRecording(true)
                val phone = launch(Dispatchers.IO) {
                    var sample = 0
                    var due = SystemClock.uptimeMillis()
                    while (isActive) {
                        val pcm = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN)
                        repeat(320) { pcm.putShort((8_000 * sin(2 * PI * 440 * sample++ / PhoneAudio.RATE)).toInt().toShort()) }
                        audio.add(pcm.array())
                        due += 20
                        delay((due - SystemClock.uptimeMillis()).coerceAtLeast(0))
                    }
                }
                suspend fun heard() = CompletableDeferred<Pair<Double, Double>>().also { result ->
                    a.getStats { report ->
                        val stats = report.statsMap.values.firstOrNull { it.type == "media-source" }?.members
                        result.complete((stats?.get("totalSamplesDuration") as? Double ?: 0.0) to (stats?.get("totalAudioEnergy") as? Double ?: 0.0))
                    }
                }.await()
                while (heard().first == 0.0) delay(50)
                delay(500)
                val before = heard()
                val began = SystemClock.elapsedRealtime()
                delay(4_000)
                val after = heard()
                val seconds = (SystemClock.elapsedRealtime() - began) / 1000.0
                phone.cancelAndJoin()
                Log.i("Couchdive", "Phone sound: ${after.first - before.first} s in $seconds s, energy ${after.second - before.second}")
                assertEquals("speed", seconds, after.first - before.first, seconds * .05)
                // WebRTC squares the peak of every 10 ms, so any gap would lower it.
                val tone = 8_000 / 32_767.0
                assertEquals("loudness", seconds * tone * tone, after.second - before.second, seconds * .002)
            }
        } finally {
            a.dispose()
            b.dispose()
            track.dispose()
            source.dispose()
            factory.dispose()
            device.release()
        }
    }
}
