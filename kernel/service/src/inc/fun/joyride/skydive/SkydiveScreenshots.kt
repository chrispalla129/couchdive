package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer

/**
 * Sends accessibility screenshots instead of mirroring the display. On a TV, mirroring makes the
 * GPU redraw the screen 60 times a second and drop video frames; a screenshot draws it once.
 */
internal class SkydiveScreenshots(private val ax: AccessibilityService) : VideoCapturer {
    companion object {
        // Android refuses accessibility screenshots less than 333 ms apart.
        const val INTERVAL_MS = 340L
        // Android 11 allows one a second.
        val SHOT_MS = if (android.os.Build.VERSION.SDK_INT < 31) 1_020L else INTERVAL_MS
        // For SkydiveVideoPictures.STILL: take pictures only when asked to and twice a minute besides. In between,
        // resend the last one: without a steady stream of pictures the AI doesn't even answer speech.
        const val STILL_INTERVAL_MS = 30_000L
        // The capture hardware refuses protected video; try it again once something else may be playing.
        const val CHIP_RETRY_MS = 30_000L
        // Connecting to it takes about 0.3 s.
        const val CHIP_WAIT_MS = 2_000L
        const val FOLLOW_UP_MS = 1_000L
        // Just past the settle time android.mjs waits for after an action.
        const val SETTLED_MS = 450L
    }
    private val main = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private lateinit var helper: SurfaceTextureHelper
    private lateinit var observer: CapturerObserver
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    @Volatile private var running = false
    private var last = 0L
    private val audio = ax.getSystemService(android.media.AudioManager::class.java)!!
    private var due = 0L
    private var followUp = false
    private var taking = false
    private var shown: Bitmap? = null
    private val tick = Runnable { check() }
    private val choice = SkydiveVideoPictures.choice(ax)
    private var chip: SkydiveChip? = null
    private var chipRefusedUntil = 0L
    private var chipWaitUntil = 0L
    // Unknown until the first picture during a video, so don't risk freezing it before then.
    private var screenshotMs = Long.MAX_VALUE
    private var way: SkydiveVideoPictures? = null

    override fun initialize(helper: SurfaceTextureHelper, context: Context, observer: CapturerObserver) {
        this.helper = helper
        this.observer = observer
    }

    override fun startCapture(width: Int, height: Int, fps: Int) {
        changeCaptureFormat(width, height, fps)
        surface = Surface(helper.surfaceTexture)
        // Like ScreenCapturerAndroid: frames drawn into the helper's surface arrive as textures.
        helper.startListening { observer.onFrameCaptured(it) }
        observer.onCapturerStarted(true)
        running = true
        if (SkydiveChip.enabled(ax)) chip = SkydiveChip(ax).also { it.start() }
        chipWaitUntil = SystemClock.uptimeMillis() + CHIP_WAIT_MS
        refresh(0, again = !audio.isMusicActive)
    }

    /** Takes a picture [afterMs] from now even while something plays, and a second later one more if [again]. */
    fun refresh(afterMs: Long, again: Boolean) {
        main.post {
            due = SystemClock.uptimeMillis() + afterMs
            followUp = followUp || again
            next(0)
        }
    }

    private fun check() {
        if (!running || taking) return
        // A screenshot of 4K video stalls the test TV for half a second, and then the player drops frames for about
        // as long to catch up with its sound. So don't take one just because the capture hardware isn't connected yet.
        if (chip?.connecting == true && audio.isMusicActive && SystemClock.uptimeMillis() < chipWaitUntil) return next(50)
        val regular = last + if (videoPictures() == SkydiveVideoPictures.STILL) STILL_INTERVAL_MS else SHOT_MS
        val wait = maxOf(minOf(regular, due), last + SHOT_MS) - SystemClock.uptimeMillis()
        if (wait <= 0) return take()
        // Never resend while a picture is due: the AI waits for that one to see what its action did.
        if (due == Long.MAX_VALUE) shown?.let { draw(it) }
        next(minOf(wait, INTERVAL_MS))
    }

    /** How to take pictures of what's playing, or null when nothing is. */
    private fun videoPictures(): SkydiveVideoPictures? {
        val now = if (!audio.isMusicActive) null else SkydiveVideoPictures.pick(
            chip?.ready == true && SystemClock.uptimeMillis() >= chipRefusedUntil, choice, screenshotMs)
        if (now != way) Log.i("Couchdive", "Pictures: ${now ?: "nothing playing"}" +
            if (screenshotMs == Long.MAX_VALUE) "" else " (screenshots take $screenshotMs ms)")
        way = now
        return now
    }

    override fun changeCaptureFormat(width: Int, height: Int, fps: Int) {
        main.post {
            this.width = width
            this.height = height
        }
        helper.setTextureSize(width, height)
    }

    private fun take() {
        if (!running) return
        last = SystemClock.uptimeMillis()
        due = if (followUp) last + FOLLOW_UP_MS else Long.MAX_VALUE
        followUp = false
        taking = true
        val pictures = videoPictures()
        if (pictures == SkydiveVideoPictures.CHIP) return chip!!.take { bitmap ->
            taking = false
            if (bitmap != null) show(bitmap)
            else {
                // Step down to a screenshot at once.
                chipRefusedUntil = SystemClock.uptimeMillis() + CHIP_RETRY_MS
                due = 0
            }
            next(0)
        }
        ax.takeScreenshot(Display.DEFAULT_DISPLAY, ax.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(shot: AccessibilityService.ScreenshotResult) {
                taking = false
                if (pictures != null) screenshotMs = SystemClock.uptimeMillis() - last
                shot.hardwareBuffer.use { buffer -> Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)?.let(::show) }
                next(0)
            }

            override fun onFailure(code: Int) {
                taking = false
                due = 0
                next(if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) 50L else 1000L)
            }
        })
    }

    private fun next(delay: Long) {
        main.removeCallbacks(tick)
        if (running) main.postDelayed(tick, delay)
    }

    private fun show(bitmap: Bitmap) {
        if (!running) return bitmap.recycle()
        draw(bitmap)
        shown?.recycle()
        shown = bitmap
    }

    // Scale the full screenshot into the stream size on the GPU.
    private fun draw(bitmap: Bitmap) {
        val target = surface ?: return
        val canvas = target.lockHardwareCanvas()
        try {
            canvas.drawBitmap(bitmap, null, Rect(0, 0, width, height), paint)
        } finally {
            target.unlockCanvasAndPost(canvas)
        }
    }

    override fun stopCapture() {
        running = false
        main.removeCallbacks(tick)
        helper.stopListening()
        main.post {
            surface?.release()
            surface = null
            shown?.recycle()
            shown = null
            chip?.close()
            chip = null
            if (screenshotMs != Long.MAX_VALUE)
                SkydiveVideoPictures.prefs(ax).edit().putLong("screenshot_ms", screenshotMs).apply()
        }
        observer.onCapturerStopped()
    }

    override fun dispose() {
        running = false
        main.removeCallbacks(tick)
    }

    override fun isScreencast() = true
}
