package inc.`fun`.joyride.skydive

import android.content.Context
import android.util.Log
import org.webrtc.RTCStats
import java.io.File
import kotlin.math.log10
import kotlin.math.roundToInt

/** Watches whether the viewer's voice is getting through, from WebRTC's statistics once a second. */
internal class SkydiveLink(private val log: (String) -> Unit, private val weakChanged: (Boolean) -> Unit) {
    private companion object {
        // Speech needs about 40 kbps. A healthy connection reports thousands, a collapsed one 30.
        const val WEAK_BPS = 100_000.0
        const val WEAK_LOSS = 0.1
        // Reacts within 2 s, but waits for 5 good seconds in a row so the notices don't flicker.
        const val WEAK_AFTER = 2
        const val GOOD_AFTER = 5
        const val LOG_EVERY = 5
    }
    private var weak = false
    private var streak = 0
    private var updates = 0
    private var energy = 0.0
    private var seconds = 0.0
    private var loudest = 0.0

    fun update(stats: Collection<RTCStats>) {
        fun find(type: String, key: String, audio: Boolean = false) = stats.firstOrNull {
            it.type == type && it.members[key] != null && (!audio || it.members["kind"] == "audio")
        }?.let { (it.members[key] as? Number)?.toDouble() }
        val bps = find("candidate-pair", "availableOutgoingBitrate")
        val loss = find("remote-inbound-rtp", "fractionLost", audio = true)
        val trip = find("candidate-pair", "currentRoundTripTime")
        val heard = find("media-source", "totalAudioEnergy", audio = true) ?: 0.0
        val duration = find("media-source", "totalSamplesDuration", audio = true) ?: 0.0
        if (duration > seconds) loudest = maxOf(loudest, (heard - energy) / (duration - seconds))
        energy = heard
        seconds = duration

        val bad = (bps != null && bps < WEAK_BPS) || (loss != null && loss >= WEAK_LOSS)
        streak = if (bad == weak) 0 else streak + 1
        val changed = streak >= if (weak) GOOD_AFTER else WEAK_AFTER
        if (changed) {
            weak = bad
            streak = 0
            weakChanged(weak)
        }
        if (++updates % LOG_EVERY != 0 && !changed) return
        log("Connection ${if (weak) "WEAK" else "ok"}: ${bps?.let { "${(it / 1000).roundToInt()} kbps" } ?: "speed unknown"}, " +
            "${trip?.let { "${(it * 1000).roundToInt()} ms" } ?: "delay unknown"}, " +
            "voice lost ${loss?.let { "${(it * 100).roundToInt()}%" } ?: "unknown"}, " +
            "microphone ${if (loudest > 0) "${(10 * log10(loudest)).roundToInt()} dB" else "silent"}")
        loudest = 0.0
    }
}

/** What the AI service sent, by kind only: never the words. */
internal fun eventKinds(json: String) = Regex("\"type\"\\s*:\\s*\"([a-z_.]{1,60})\"").findAll(json)
    .map { it.groupValues[1] }.distinct().joinToString()

/** A TV's own log can be overwritten within minutes, so keep Couchdive's lines from recent sessions in a file. */
internal class SessionLog(context: Context) : AutoCloseable {
    private val process = try {
        val file = File(context.getExternalFilesDir(null), "couchdive.log")
        if (file.length() > 256 * 1024) file.renameTo(File(file.path + ".old"))
        // Not logcat's own -f: on the test TV it holds lines back and loses them when stopped.
        ProcessBuilder("logcat", "-v", "time", "-T", "1", "Couchdive:V", "*:S")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(file)).start()
    } catch (error: Exception) {
        Log.w("Couchdive", "No session log: ${error.javaClass.simpleName}")
        null
    }
    override fun close() { process?.destroy() }
}
