package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * A remote's arrows and Select for Android 11 and 12, which don't let accessibility services press them. Goes through
 * the TV's own adb once its owner allows it, or else moves the focus itself, which apps that draw their own don't notice.
 */
internal class SkydiveKeys(private val ax: AccessibilityService) : Closeable {
    companion object {
        private const val PREFERENCE = "adb_keys"
        val needed = Build.VERSION.SDK_INT < 33
        // Android 11's input command takes most of a second to start, so keep KeyPresser running instead.
        private val SLOW_INPUT = Build.VERSION.SDK_INT < 31
        fun enabled(context: Context) = needed && SkydiveVideoPictures.prefs(context).getBoolean(PREFERENCE, false)
        private fun setEnabled(context: Context, on: Boolean) =
            SkydiveVideoPictures.prefs(context).edit().putBoolean(PREFERENCE, on).apply()

        /** Asks the owner to allow Couchdive's adb key; blocks until they answer. Null on success, or what went wrong. */
        fun turnOn(context: Context): Exception? = try {
            LocalAdb.withStoredKey().use { it.connect(approvalMs = 90_000, ask = true) }
            setEnabled(context, true)
            null
        } catch (error: Exception) {
            Log.w("Couchdive", "Button presses setup failed: ${error.javaClass.simpleName}")
            error
        }

        fun turnOff(context: Context) {
            setEnabled(context, false)
            if (!SkydiveChip.enabled(context)) LocalAdb.forgetKey()
        }

        /** Android 13's actions, as key codes and focus directions. */
        private val KEYS = mapOf(
            AccessibilityService.GLOBAL_ACTION_DPAD_UP to (KeyEvent.KEYCODE_DPAD_UP to View.FOCUS_UP),
            AccessibilityService.GLOBAL_ACTION_DPAD_DOWN to (KeyEvent.KEYCODE_DPAD_DOWN to View.FOCUS_DOWN),
            AccessibilityService.GLOBAL_ACTION_DPAD_LEFT to (KeyEvent.KEYCODE_DPAD_LEFT to View.FOCUS_LEFT),
            AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT to (KeyEvent.KEYCODE_DPAD_RIGHT to View.FOCUS_RIGHT),
            AccessibilityService.GLOBAL_ACTION_DPAD_CENTER to (KeyEvent.KEYCODE_DPAD_CENTER to null))
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Couchdive-keys") }
    private var adb: LocalAdb? = null
    // These three belong to the main thread.
    var allowed = enabled(ax)
        private set
    private var pending = 0
    private val waiting = ArrayList<() -> Unit>()

    /** Presses one of Android 13's GLOBAL_ACTION_DPAD keys. */
    fun press(action: Int): Boolean {
        val (code, direction) = KEYS.getValue(action)
        if (!allowed) return moveFocus(direction)
        pending++
        try {
            worker.execute {
                val sent = send(code)
                main.post {
                    if (!sent) {
                        Log.w("Couchdive", "Button presses unavailable, moving the focus instead")
                        allowed = false
                        moveFocus(direction)
                    }
                    if (--pending == 0) waiting.toList().also { waiting.clear() }.forEach { it() }
                }
            }
        } catch (_: RejectedExecutionException) { pending--; return false }
        return true
    }

    /** Runs [then] once every key has been pressed, so the AI looks at the screen after them, not before. */
    fun afterPresses(then: () -> Unit) { if (pending == 0) then() else waiting += then }

    // Connecting now keeps the first press from waiting for it.
    init { if (allowed) worker.execute { runCatching { connection() } } }

    private fun connection() = adb ?: LocalAdb.withStoredKey().also {
        adb = it
        it.connect(approvalMs = 5_000, ask = false)
        if (SLOW_INPUT) it.start("CLASSPATH='${ax.applicationInfo.sourceDir}' app_process / ${KeyPresser::class.java.name}")
    }

    private fun send(code: Int): Boolean {
        // The TV may have closed a connection that sat unused, so try a new one once.
        repeat(2) {
            try {
                if (!SLOW_INPUT) connection().shell("input keyevent $code")
                else connection().ask("$code").let { if (it != "ok") throw IOException(it) }
                return true
            } catch (error: Exception) {
                Log.w("Couchdive", "Button press failed: ${error.javaClass.simpleName}: ${error.message}")
                runCatching { adb?.close() }
                adb = null
            }
        }
        return false
    }

    /** Null selects. */
    private fun moveFocus(direction: Int?): Boolean {
        val node = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (direction != null) return node.focusSearch(direction)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS) == true
        return generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
            ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    override fun close() {
        worker.execute { runCatching { adb?.close() } }
        worker.shutdown()
    }
}

/** Runs as the TV's debugging user, outside the app, and presses the key code on each line it's sent. */
internal object KeyPresser {
    @JvmStatic fun main(args: Array<String>) {
        // What Android 11's own input command uses.
        val type = Class.forName("android.hardware.input.InputManager")
        val manager = type.getMethod("getInstance").invoke(null)
        val inject = type.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        for (line in generateSequence(::readLine)) {
            val now = SystemClock.uptimeMillis()
            val ok = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).all { action ->
                inject.invoke(manager, KeyEvent(now, now, action, line.trim().toInt(), 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD), 2) as Boolean // Waits until it's handled.
            }
            println(if (ok) "ok" else "not pressed")
        }
    }
}
