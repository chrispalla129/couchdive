@file:Suppress("DEPRECATION") // android.hardware.Camera
package inc.`fun`.ripcord

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Camera
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import inc.`fun`.joyride.PhoneTv
import java.io.IOException
import java.util.concurrent.FutureTask
import kotlin.math.abs
import kotlin.math.roundToInt

// Otherwise it skips rows and misses codes across the room.
private val SMALL = mapOf(DecodeHintType.TRY_HARDER to true)

/** Every QR code in a picture, because the TV shows two side by side. */
internal fun readQrCodes(brightness: ByteArray, width: Int, height: Int): List<String> = try {
    QRCodeMultiReader().decodeMultiple(BinaryBitmap(HybridBinarizer(
        PlanarYUVLuminanceSource(brightness, width, height, 0, 0, width, height, false))), SMALL).map { it.text }
} catch (_: ReaderException) { emptyList() }

/**
 * Finds the TV's connect code with the camera and returns its text.
 * shortcut: uses Android's old camera API, which needs a tenth of the code; move to camera2 if a phone ever drops it.
 */
class ScanActivity : Activity(), SurfaceHolder.Callback, Camera.PreviewCallback {
    companion object {
        const val CODE = "code"
        const val NO_CAMERA = RESULT_FIRST_USER
    }
    private lateinit var root: FrameLayout
    private lateinit var picture: SurfaceView
    private val hint by lazy { label(17f, Color.WHITE) }
    private val thread = HandlerThread("Ripcord-camera").apply { start() }
    private val worker = Handler(thread.looper)
    private var showing = false
    // Belongs to the worker.
    private var camera: Camera? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        picture = SurfaceView(this).apply {
            holder.addCallback(this@ScanActivity)
            contentDescription = getString(R.string.zoom)
            setOnClickListener { worker.post(::zoom) }
        }
        hint.setText(R.string.scan_help)
        hint.setShadowLayer(8f, 0f, 0f, Color.BLACK)
        root = FrameLayout(this).apply { addView(picture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER)) }
        root.addView(FrameLayout(this).apply {
            keepClearOfSystemBars()
            addView(hint, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply { setMargins(dp(30), dp(40), dp(30), 0) })
            addView(pill(false).apply {
                setText(android.R.string.cancel)
                setOnClickListener { finish() }
            }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { setMargins(dp(30), 0, dp(30), dp(24)) })
        })
        setContentView(root)
        if (state == null && !allowed()) requestPermissions(arrayOf(Manifest.permission.CAMERA), 0)
    }

    private fun allowed() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (grants.isNotEmpty() && !allowed()) noCamera()
    }

    override fun onResume() { super.onResume(); showing = true; open() }
    override fun onPause() { showing = false; close(); super.onPause() }
    override fun onDestroy() { thread.quitSafely(); super.onDestroy() }
    override fun surfaceCreated(holder: SurfaceHolder) = open()
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) = close()

    private fun open() {
        if (!showing || !allowed() || !picture.holder.surface.isValid) return
        val turned = display!!.rotation * 90
        worker.post {
            if (camera != null) return@post
            try {
                val opened = Camera.open(0).also { camera = it }
                val info = Camera.CameraInfo().also { Camera.getCameraInfo(0, it) }
                val angle = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) (720 - info.orientation - turned) % 360
                    else (info.orientation - turned + 360) % 360
                opened.setDisplayOrientation(angle)
                val settings = opened.parameters
                // Sharp enough for a code across the room.
                val size = settings.supportedPreviewSizes.minBy { abs(it.width - 1920) + abs(it.height - 1080) }
                settings.setPreviewSize(size.width, size.height)
                Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE.let { if (it in settings.supportedFocusModes) settings.focusMode = it }
                opened.parameters = settings
                opened.setPreviewDisplay(picture.holder)
                opened.startPreview()
                opened.setOneShotPreviewCallback(this)
                runOnUiThread { if (angle % 180 == 0) fill(size.width, size.height) else fill(size.height, size.width) }
            } catch (error: Exception) { // The old API throws plain RuntimeExceptions, such as when another app has the camera.
                if (error !is RuntimeException && error !is IOException) throw error
                Log.w("Ripcord", "Camera failed: ${error.message}")
                runOnUiThread(::noCamera)
            }
        }
    }

    /** Between everything and about twice as close, for a TV across the room. */
    private fun zoom() {
        val open = camera ?: return
        val settings = open.parameters
        if (!settings.isZoomSupported) return
        // In hundredths, smallest first.
        settings.zoom = if (settings.zoom > 0) 0 else settings.zoomRatios.indexOfLast { it <= 220 }
        open.parameters = settings
    }

    /** Covers the screen without stretching the picture. */
    private fun fill(width: Int, height: Int) {
        val scale = maxOf(root.width / width.toFloat(), root.height / height.toFloat())
        picture.layoutParams = FrameLayout.LayoutParams((width * scale).roundToInt(), (height * scale).roundToInt(), Gravity.CENTER)
    }

    /** Waits, because the camera must be gone before its surface is. */
    private fun close() {
        val closing = FutureTask { camera?.release(); camera = null }
        if (worker.post(closing)) closing.get()
    }

    override fun onPreviewFrame(data: ByteArray?, from: Camera) {
        if (camera !== from) return
        // The picture starts with one byte of brightness per pixel; its colours aren't needed.
        val size = from.parameters.previewSize
        val codes = if (data == null) emptyList() else readQrCodes(data, size.width, size.height)
        val connect = codes.firstOrNull { PhoneTv.scanned(it) != null }
        if (connect != null) runOnUiThread {
            setResult(RESULT_OK, Intent().putExtra(CODE, connect))
            finish()
        } else {
            if (codes.isNotEmpty()) runOnUiThread { hint.setText(R.string.scan_wrong) }
            from.setOneShotPreviewCallback(this)
        }
    }

    private fun noCamera() {
        setResult(NO_CAMERA)
        finish()
    }
}
