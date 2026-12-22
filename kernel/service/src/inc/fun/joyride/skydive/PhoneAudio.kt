package inc.`fun`.joyride.skydive

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Sound from a phone, evened out for WebRTC, which takes 10 ms at a time at whatever rate the TV uses. */
internal class PhoneAudio {
    companion object {
        const val RATE = PhoneLink.RATE
        const val BLOCK = PhoneLink.BLOCK
        private const val READY = 6
        private const val FULL = 30
    }
    private val blocks = ArrayDeque<ShortArray>()
    private var flowing = false
    private var last: Short = 0
    private var due = 0L

    /** Takes whole blocks as they arrive. Too many means the TV fell behind, so the oldest go. */
    @Synchronized fun add(pcm: ByteArray) {
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        while (samples.remaining() >= BLOCK) blocks.addLast(ShortArray(BLOCK).also { samples.get(it) })
        if (blocks.size > FULL) while (blocks.size > READY) blocks.removeFirst()
    }

    /** The next block, or null for silence: after a gap, a few must arrive before they play. */
    @Synchronized fun next(): ShortArray? {
        if (!flowing && blocks.size < READY) return null
        return blocks.removeFirstOrNull().also { flowing = it != null }
    }

    @Synchronized fun clear() { blocks.clear(); flowing = false }

    /** Fills WebRTC's 10 ms [buffer] and takes 10 ms over it, as a microphone would. */
    fun fill(buffer: ByteBuffer, channels: Int) {
        val now = System.nanoTime()
        due += 10_000_000
        if (now - due !in -20_000_000..100_000_000) due = now
        if (due > now) Thread.sleep((due - now) / 1_000_000, ((due - now) % 1_000_000).toInt())
        val out = buffer.duplicate().order(ByteOrder.nativeOrder()).apply { clear() }.asShortBuffer()
        resample(next() ?: ShortArray(BLOCK), buffer.capacity() / 2 / channels).forEach { sample -> repeat(channels) { out.put(sample) } }
    }

    /** Stretches a block to [size] samples, carrying on from the one before. */
    fun resample(block: ShortArray, size: Int): ShortArray {
        val from = shortArrayOf(last) + block
        last = block.last()
        return ShortArray(size) {
            val at = (it + 1) * block.size.toDouble() / size
            val left = at.toInt()
            val right = minOf(left + 1, block.size)
            (from[left] + (at - left) * (from[right] - from[left])).roundToInt().toShort()
        }
    }
}
