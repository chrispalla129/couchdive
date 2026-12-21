package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
    private val shoot = Runnable { take() }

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
        main.post(shoot)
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
        ax.takeScreenshot(Display.DEFAULT_DISPLAY, ax.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(shot: AccessibilityService.ScreenshotResult) {
                shot.hardwareBuffer.use { buffer ->
                    val bitmap = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)
                    if (running && bitmap != null) draw(bitmap)
                    bitmap?.recycle()
                }
                next(maxOf(0L, last + INTERVAL_MS - SystemClock.uptimeMillis()))
            }

            override fun onFailure(code: Int) {
                next(if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) 50L else 1000L)
            }
        })
    }

    private fun next(delay: Long) {
        if (running) main.postDelayed(shoot, delay)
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
        main.removeCallbacks(shoot)
        helper.stopListening()
        main.post {
            surface?.release()
            surface = null
        }
        observer.onCapturerStopped()
    }

    override fun dispose() {
        running = false
        main.removeCallbacks(shoot)
    }

    override fun isScreencast() = true
}
