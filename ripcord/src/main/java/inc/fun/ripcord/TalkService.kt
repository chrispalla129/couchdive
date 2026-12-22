package inc.`fun`.ripcord

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.PhoneTv
import inc.`fun`.joyride.skydive.PhoneLink
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.CertificateException

/** Sends this phone's microphone to the paired TV, also with the screen off, until either side stops. */
class TalkService : Service() {
    enum class Phase { IDLE, CONNECTING, LISTENING }
    data class State(val phase: Phase = Phase.IDLE, val message: String = "", val level: Float = 0f)
    companion object {
        private val main = Handler(Looper.getMainLooper())
        /** Called on the main thread after [state] changes. */
        var changed: () -> Unit = {}
        @Volatile var state = State()
            private set

        @Synchronized fun update(change: (State) -> State) {
            state = change(state)
            main.post { changed() }
        }
        // Longer than the TV waits before it gives up on the phone.
        private const val RETRY_MS = 12_000L
    }
    @Volatile private var running = false
    @Volatile private var link: PhoneLink? = null
    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stop(); return START_NOT_STICKY }
        val tv = PhoneTv.saved(this)
        if (running || tv == null) { if (!running) stopSelf(); return START_NOT_STICKY }
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel("phone", getString(R.string.phone_channel), NotificationManager.IMPORTANCE_LOW))
        val halt = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        startForeground(2, Notification.Builder(this, "phone").setSmallIcon(R.drawable.notification)
            .setContentTitle(getString(R.string.phone_talking, tv.name)).setContentText(getString(R.string.phone_tap_to_stop))
            .setContentIntent(halt).setOngoing(true).build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        running = true
        update { State(Phase.CONNECTING) }
        // Longer than any session lasts.
        awake = getSystemService(PowerManager::class.java)!!.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ripcord:talk")
            .apply { acquire(3 * 60 * 60_000L) }
        Thread({ finish(talk(tv)) }, "Ripcord-link").start()
        Thread(::record, "Ripcord-mic").start()
        return START_NOT_STICKY
    }

    /** Stays connected until the session ends, and returns what to tell the person. */
    private fun talk(saved: PhoneTv): String {
        var tv = saved
        var until = SystemClock.elapsedRealtime() + RETRY_MS
        var failures = 0
        while (running) {
            try {
                tv.connect().use { connection ->
                    connection.write(PhoneLink.START)
                    link = connection
                    while (true) {
                        val message = connection.read()
                        until = SystemClock.elapsedRealtime() + RETRY_MS
                        failures = 0
                        if (message.type != PhoneLink.STATE || message.data.isEmpty()) continue
                        when (message.data[0].toInt()) {
                            PhoneLink.CONNECTING -> update { State(Phase.CONNECTING) }
                            PhoneLink.LISTENING -> update { State(Phase.LISTENING) }
                            PhoneLink.ENDED -> return String(message.data, 1, message.data.size - 1)
                        }
                    }
                }
            } catch (_: PhoneTv.Refused) {
                return getString(R.string.phone_refused)
            } catch (error: IOException) {
                Log.w("Ripcord", "Phone link: ${error.javaClass.simpleName}")
                link = null
                if (!running) break
                update { State(Phase.CONNECTING) }
                // Another device has this address now, or the TV forgot its phones.
                val stranger = generateSequence<Throwable>(error) { it.cause }.any { it is CertificateException }
                // Usually the Wi-Fi only dropped for a moment, so look elsewhere only if the TV stays away.
                if (++failures == 2 || stranger) {
                    val found = tv.find(this)
                    if (found == null && stranger) return getString(R.string.phone_refused)
                    found?.let { tv = it; it.save(this) }
                }
                if (SystemClock.elapsedRealtime() > until) return getString(R.string.phone_unreachable, tv.name)
                SystemClock.sleep(500)
            }
        }
        return ""
    }

    @SuppressLint("MissingPermission") // MainActivity checks it first.
    private fun record() {
        val chunk = ShortArray(PhoneLink.BLOCK * 2)
        val pcm = ByteBuffer.allocate(chunk.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        var recorder: AudioRecord? = null
        var count = 0
        var peak = 0
        try {
            recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, PhoneLink.RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(chunk.size * 8,
                    AudioRecord.getMinBufferSize(PhoneLink.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)))
            recorder.startRecording()
            while (running) {
                if (recorder.read(chunk, 0, chunk.size) != chunk.size) throw IOException("No sound")
                chunk.forEach { peak = maxOf(peak, kotlin.math.abs(it.toInt())) }
                // Failing to send only means the connection dropped, which talk() is already mending.
                try {
                    link?.let {
                        pcm.clear()
                        pcm.asShortBuffer().put(chunk)
                        it.write(PhoneLink.AUDIO, pcm.array())
                        if (count % 100 == 0) it.write(PhoneLink.PING)
                    }
                } catch (_: IOException) { link = null }
                if (++count % 5 == 0) {
                    val level = (peak / 8_000f).coerceAtMost(1f)
                    peak = 0
                    update { if (it.phase == Phase.LISTENING) it.copy(level = level) else it }
                }
            }
        } catch (error: Exception) {
            Log.w("Ripcord", "Phone microphone failed: ${error.javaClass.simpleName}")
            if (running) finish(getString(R.string.phone_no_microphone))
        } finally { recorder?.release() }
    }

    private fun stop() {
        val connection = link
        if (!running || connection == null) return finish("")
        // The TV answers that the session ended, which finishes this service.
        Thread { runCatching { connection.write(PhoneLink.STOP) }; SystemClock.sleep(1_500); finish("") }.start()
    }

    @Synchronized private fun finish(message: String) {
        if (running) update { State(message = message) }
        running = false
        link?.let { Thread(it::close).start() }
        link = null
        awake?.let { if (it.isHeld) it.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { if (running) finish(""); super.onDestroy() }
}
