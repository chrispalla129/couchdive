package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import inc.`fun`.joyride.MainActivity
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Starting a test stops the app, which turns its accessibility service off. */
internal fun turnControlsOn(): SkydiveWindows {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val shell = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    for (value in listOf("\"\"", "${context.packageName}/${SkydiveWindows::class.java.name}"))
        if (SkydiveWindows.instance == null) ParcelFileDescriptor.AutoCloseInputStream(
            shell.executeShellCommand("settings put secure enabled_accessibility_services $value")).use { it.readBytes() }
    val deadline = SystemClock.uptimeMillis() + 10_000
    while (SkydiveWindows.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
    return checkNotNull(SkydiveWindows.instance) { "Couchdive Controls didn't start" }
}

/** What Android 13 does for Couchdive and older versions don't. Turns Couchdive Controls on. */
class OldAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var ax: SkydiveWindows

    @Before fun controls() {
        assumeTrue(SkydiveKeys.needed)
        instrumentation.setInTouchMode(false) // Nothing has focus in touch mode, which a remote never uses.
        ax = turnControlsOn()
    }

    private fun <T> onMain(body: () -> T): T {
        val result = CompletableFuture<T>()
        instrumentation.runOnMainSync { result.complete(body()) }
        return result.get()
    }

    private fun focused() = Rect().also { ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.getBoundsInScreen(it) }

    private fun press(keys: SkydiveKeys, action: Int): Boolean {
        val done = CompletableFuture<Unit>()
        val began = SystemClock.uptimeMillis()
        val ok = onMain { keys.press(action).also { keys.afterPresses { done.complete(Unit) } } }
        done.get(15, TimeUnit.SECONDS)
        Log.i("Couchdive", "Press $action took ${SystemClock.uptimeMillis() - began} ms")
        SystemClock.sleep(600)
        return ok
    }

    private fun movesTheFocus(adb: Boolean) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        SystemClock.sleep(3_000)
        val keys = onMain { SkydiveKeys(ax) }
        val start = focused()
        assertFalse("something has focus", start.isEmpty)
        assertTrue(press(keys, AccessibilityService.GLOBAL_ACTION_DPAD_DOWN))
        assertNotEquals("down", start, focused())
        assertTrue(press(keys, AccessibilityService.GLOBAL_ACTION_DPAD_UP))
        assertEquals("back up", start, focused())
        val window = ax.rootInActiveWindow.findFocus(AccessibilityNodeInfo.FOCUS_INPUT).hashCode()
        assertTrue(press(keys, AccessibilityService.GLOBAL_ACTION_DPAD_CENTER))
        assertNotEquals("select opens it", window, ax.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT).hashCode())
        assertEquals("through adb", adb, onMain { keys.allowed })
        onMain { keys.close() }
    }

    @Test fun pressesButtonsThroughAdb() {
        assumeTrue(SkydiveKeys.enabled(context))
        movesTheFocus(adb = true)
    }

    @Test fun movesTheFocusWithoutAdb() {
        val prefs = SkydiveVideoPictures.prefs(context)
        val saved = prefs.getBoolean("adb_keys", false)
        prefs.edit().putBoolean("adb_keys", false).commit()
        try { movesTheFocus(adb = false) } finally { prefs.edit().putBoolean("adb_keys", saved).commit() }
    }

    @Test fun typesWithoutAnInputMethod() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var field: EditText
            scenario.onActivity {
                field = EditText(it).apply { setSingleLine(); id = android.R.id.edit }
                it.setContentView(field)
                field.requestFocus()
            }
            SystemClock.sleep(1_000)
            val node = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            val target = SkydiveWindows.Target(node.windowId, context.packageName, null, node)
            fun text(value: String) = SkydiveEditor.apply(ax, target, JSONObject(), value).also { SystemClock.sleep(300) }
            fun key(value: String) = SkydiveEditor.apply(ax, target, JSONObject().put("key", value), null).also { SystemClock.sleep(300) }
            assertTrue(text("shark"))
            assertTrue(text(" tank"))
            assertEquals("shark tank", onMain { field.text.toString() })
            assertTrue(key("backspace"))
            assertEquals("shark tan", onMain { field.text.toString() })
            assertTrue(key("ctrl+a"))
            assertTrue(key("backspace"))
            assertEquals("", onMain { field.text.toString() })
            assertTrue(text("reef"))
            assertTrue(key("ctrl+a"))
            assertTrue(text("whale"))
            assertEquals("whale", onMain { field.text.toString() })
            val entered = CompletableFuture<Unit>()
            onMain { field.setOnEditorActionListener { _, _, _ -> entered.complete(Unit) } }
            assertTrue(key("enter"))
            entered.get(2, TimeUnit.SECONDS)
        }
    }

    @Test fun takesPicturesAsOftenAsAndroidAllows() {
        fun shot() = CompletableFuture<Int>().also { result ->
            ax.takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(shot: AccessibilityService.ScreenshotResult) { shot.hardwareBuffer.close(); result.complete(0) }
                override fun onFailure(code: Int) { result.complete(code) }
            })
        }.get(5, TimeUnit.SECONDS)
        SystemClock.sleep(1_100)
        repeat(3) {
            val began = SystemClock.uptimeMillis()
            assertEquals("picture $it", 0, shot())
            SystemClock.sleep((SkydiveScreenshots.SHOT_MS - (SystemClock.uptimeMillis() - began)).coerceAtLeast(0))
        }
    }
}
