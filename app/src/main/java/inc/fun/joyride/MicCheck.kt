package inc.`fun`.joyride

import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.os.Handler
import android.os.Looper
import kotlin.math.log10

/** Tells speech from background sound, and a working microphone from one that's switched off. */
internal class SpeechMeter {
    enum class State { LISTENING, HEARD, SILENT }
    private var floor: Double? = null
    private var loud = 0
    private var empty = 0
    var state = State.LISTENING
        private set

    /** Takes the loudness of 0.1 s of sound in dB, or null if it was digital silence. */
    fun add(db: Double?): State {
        if (db == null) {
            loud = 0
            if (++empty >= 20 && state == State.LISTENING) state = State.SILENT
            return state
        }
        empty = 0
        if (state == State.SILENT) state = State.LISTENING
        // Follows the quietest sound, rising 1 dB a second in case the room gets louder.
        val quiet = minOf(db, (floor ?: db) + .1).also { floor = it }
        loud = if (db > quiet + 12 && db > -60) loud + 1 else 0
        if (loud >= 3) state = State.HEARD
        return state
    }
}

/** Listens the way a session does. Nothing is saved or sent. */
internal class MicCheck(private val update: (SpeechMeter.State, Float) -> Unit) {
    companion object {
        private const val RATE = 16_000
        private val NAMES = mapOf(
            AudioDeviceInfo.TYPE_BUILTIN_MIC to "built-in microphone",
            AudioDeviceInfo.TYPE_USB_DEVICE to "USB microphone",
            AudioDeviceInfo.TYPE_USB_HEADSET to "USB headset",
            AudioDeviceInfo.TYPE_WIRED_HEADSET to "wired headset",
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO to "Bluetooth headset",
            AudioDeviceInfo.TYPE_BLE_HEADSET to "Bluetooth headset")
        /** Not Android's microphone feature flag: the test TV has a microphone but doesn't declare one. */
        fun microphones(context: Context) = context.getSystemService(AudioManager::class.java)!!
            .getDevices(AudioManager.GET_DEVICES_INPUTS).mapNotNull { NAMES[it.type] }.distinct()
    }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = true

    @SuppressLint("MissingPermission") // MainActivity checks it first.
    private val thread = Thread({
        val chunk = ShortArray(RATE / 10)
        val meter = SpeechMeter()
        var record: AudioRecord? = null
        try {
            record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(chunk.size * 4,
                    AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)))
            record.startRecording()
            while (running) {
                val count = record.read(chunk, 0, chunk.size)
                if (count <= 0) break
                val power = (0 until count).sumOf { chunk[it] * chunk[it].toDouble() } / count / (32768.0 * 32768.0)
                val db = if (power == 0.0) null else 10 * log10(power)
                val state = meter.add(db)
                val level = (((db ?: -60.0) + 60) / 50).coerceIn(0.0, 1.0).toFloat()
                main.post { if (running) update(state, level) }
            }
        } catch (error: Exception) {
            android.util.Log.w("Couchdive", "Microphone check failed: ${error.javaClass.simpleName}")
        } finally { record?.release() }
        if (running) main.post { if (running) update(SpeechMeter.State.SILENT, 0f) }
    }, "Couchdive-mic-check").apply { start() }

    fun stop() { running = false }
}
