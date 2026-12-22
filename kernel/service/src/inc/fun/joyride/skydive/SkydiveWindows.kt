package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.*
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import inc.`fun`.joyride.ChatLogin
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.StartWidget

class SkydiveWindows : AccessibilityService() {
    companion object {
        private val VOLUME_KEYS = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)
        var instance: SkydiveWindows? = null
            private set
        // While Couchdive's button picker is open, every key goes to the picker.
        @Volatile var learning = false
        // Keys a remote needs for navigating, never offered as the Couchdive button.
        val RESERVED_KEYS = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_TAB)
        private fun prefs(context: android.content.Context) =
            context.getSharedPreferences("setup", android.content.Context.MODE_PRIVATE)
        /** The remote button that starts and stops Couchdive; KEYCODE_UNKNOWN means none. */
        fun remoteKey(context: android.content.Context) = prefs(context).getInt("remote_key", KeyEvent.KEYCODE_INFO)
        fun setRemoteKey(context: android.content.Context, code: Int) = prefs(context).edit().putInt("remote_key", code).apply()
        fun remoteKeyName(context: android.content.Context): String = when (val code = remoteKey(context)) {
            KeyEvent.KEYCODE_UNKNOWN -> "Off"
            else -> KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_").removePrefix("PROG_").split('_')
                .joinToString(" ") { it.lowercase().replaceFirstChar(Char::uppercase) }
        }
    }
    /** Runs while a phone is paired, or could be because the pairing code is on screen. */
    internal var phones: PhoneServer? = null
        private set

    internal fun openToPhones(open: Boolean) {
        if (open == (phones != null)) return
        phones?.close()
        phones = if (!open) null else try { PhoneServer(this) } catch (error: Exception) {
            android.util.Log.w("Couchdive", "Phone link failed: ${error.javaClass.simpleName}")
            null
        }
    }

    override fun onServiceConnected() {
        instance = this
        if (PhoneServer.phone(this) != null) openToPhones(true)
        // Restore Joy if Android killed the previous process before the session could end.
        StartWidget.refresh(this)
        MainActivity.update()
    }
    override fun onUnbind(intent: Intent): Boolean {
        dismissEndAlert()
        binding = null
        instance = null
        SkydiveForeground.active?.end()
        openToPhones(false)
        MainActivity.update()
        return super.onUnbind(intent)
    }
    override fun onInterrupt() { SkydiveForeground.active?.end() }

    // The remote's mic button goes straight to Google's assistant, so a spare button starts or stops Couchdive.
    override fun onKeyEvent(event: KeyEvent): Boolean {
        val key = remoteKey(this)
        // A press from a real remote (not one Couchdive injected) means the viewer is taking over, except volume.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && event.keyCode != key &&
            event.keyCode !in VOLUME_KEYS &&
            event.deviceId != android.view.KeyCharacterMap.VIRTUAL_KEYBOARD && event.device?.isVirtual == false)
            SkydiveForeground.active?.remotePressed()
        if (learning || key == KeyEvent.KEYCODE_UNKNOWN || event.keyCode != key) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val session = SkydiveForeground.active
            when {
                session != null -> session.end()
                // A TV needs no screen sharing prompt, so start over the current app when nothing else is needed.
                packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) && ChatLogin(this).signedIn &&
                    checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED ->
                    startForegroundService(Intent(this, SkydiveForeground::class.java).putExtra("task", ""))
                else -> startActivity(Intent().setClassName(this, "$packageName.WidgetStart").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        return true // Consume both halves of the press so the button's usual action doesn't run.
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val active = SkydiveForeground.active ?: return
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) active.interruptInput()
        active.observe()
    }

    // The non-interactive pill outlives the foreground session.
    private var endAlert: View? = null

    internal fun dismissEndAlert() {
        val banner = endAlert ?: return
        endAlert = null
        if (banner.parent != null) getSystemService(WindowManager::class.java)?.removeViewImmediate(banner)
    }

    internal fun keepEndPill(pill: View, durationMs: Long) {
        dismissEndAlert()
        endAlert = pill
        pill.postDelayed({ if (endAlert === pill) dismissEndAlert() }, durationMs)
    }

    // Some editors offer an Android input connection without exposing a view tree.
    // A new input session retires old pictures, even for two fields in the same window.
    class Binding(val window: Int, val app: String) {
        fun matches(id: Int, pkg: String?, type: Int) =
            window == id && app.isNotBlank() && app == pkg &&
                type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && !SkydiveEditor.sensitive(type)
    }
    private var binding: Binding? = null

    internal fun clearBinding() { binding = null }

    /** Android 13 lets this service type into a field directly; before that it can only replace its text. */
    internal val ime get() = if (Build.VERSION.SDK_INT >= 33) inputMethod else null

    @RequiresApi(33)
    override fun onCreateInputMethod() = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val active = SkydiveForeground.active ?: return
            val window = windows.firstOrNull { it.isFocused }
            binding = if (window != null && window.isActive && attribute.packageName != null)
                Binding(window.id, attribute.packageName) else null
            active.observe()
        }
        override fun onFinishInput() {
            super.onFinishInput()
            binding = null
            SkydiveForeground.active?.observe()
        }
    }

    data class Target(val id: Int, val app: String, val keyboard: Int?, val editor: AccessibilityNodeInfo?,
                      val input: Binding? = null)
    @SuppressLint("NewApi") // A binding, and so its input method, only exists from Android 13.
    fun target(): Target? {
        if (instance !== this || getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked ||
            !getSystemService(PowerManager::class.java)!!.isInteractive) return null
        val all = windows
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (focused.displayId != 0) return null
        if (binding?.window != focused.id) binding = null
        val root = focused.root
        // A system window must identify itself through its tree, never a stale editor binding.
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val input = if (root == null) {
            val bound = binding ?: return null
            val ime = ime ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !bound.matches(focused.id, info.packageName, info.inputType)) return null
            bound
        } else null
        val pkg = root?.packageName?.toString() ?: input?.app ?: return null
        if (pkg == packageName || !navigationAllowed(focused.type, pkg, root)) return null
        val field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && (field.isPassword || SkydiveEditor.sensitive(field.inputType))) return null
        return Target(focused.id, pkg, all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { it.isEditable }, input)
    }
}

// Match specific panel contents because System UI also owns confirmation dialogs.
private val systemPanelIds = listOf(
    "notification_stack_scroller", "qs_panel", "quick_settings_panel",
    "volume_panel_expand_view_contents"
)

private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
    if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() })
        return true

    // Compose exposes VolumePanel on a virtual node that Android's ID search can miss.
    // Look only near the root so unrelated dialogs never require a full tree walk.
    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(this)
    var remaining = 24
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
        for (i in 0 until minOf(node.childCount, remaining)) {
            remaining--
            node.getChild(i)?.let(pending::addLast)
        }
    }
    return false
}

internal fun navigationAllowed(type: Int, pkg: String, root: AccessibilityNodeInfo?): Boolean {
    if (type != AccessibilityWindowInfo.TYPE_APPLICATION && type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
    return when (pkg) {
        "com.android.systemui" -> root?.isNavigationPanel() == true
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller" -> false
        else -> type == AccessibilityWindowInfo.TYPE_APPLICATION
    }
}
