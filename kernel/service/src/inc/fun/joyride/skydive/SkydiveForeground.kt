package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.view.KeyEvent
import android.os.*
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import inc.`fun`.joyride.MainActivity
import inc.`fun`.joyride.R
import inc.`fun`.joyride.StartWidget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class SkydiveForeground : android.app.Service() {
    companion object {
        private val current = MutableStateFlow<SkydiveForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }
    private val main = Handler(Looper.getMainLooper())
    private val timing by lazy { JSONObject(assets.open("skydive/timing.json").bufferedReader()
        .use { it.readText() }) }
    private val transport get() = timing.getJSONObject("transport")
    val handshake get() = transport.getInt("skydiveHandshakeMs")
    private val deadline = Runnable { end("Connection timed out") }
    private val start = SystemClock.elapsedRealtime()
    private lateinit var ax: SkydiveWindows
    private lateinit var screen: Rect
    private var controls: SkydiveOverlays? = null
    private var gesture: SkydiveGesture? = null
    private var peer: SkydivePeer? = null
    private var microphone: SessionMicrophone? = null
    internal val muted get() = microphone?.muted
    private var target: SkydiveWindows.Target? = null
    // Spotlight arms a quick app launch: typed text within this window names the app.
    private var launcherArmed = 0L
    private var launchedUntil = 0L
    private val LAUNCHER_ARMED_MS = 15_000L
    private var serial = 0L
    private var w = 0
    private var h = 0
    private var count = 0
    // Use the encoder clock. Main-thread delivery can batch several callbacks.
    private var secondStart = 0L
    private var inSecond = 0
    private var peak = 0
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.getParcelableExtra("projection", Intent::class.java)
        val task = intent?.getStringExtra("task")
        val access = SkydiveWindows.instance
        // TVs send screenshots, so they need no screen sharing grant.
        val tv = packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        if (access == null || task == null || (projection == null && !tv)) { stopSelf(); return START_NOT_STICKY }
        ax = access
        ax.dismissEndAlert()
        val manager = getSystemService(NotificationManager::class.java)!!
        manager.createNotificationChannel(NotificationChannel("session", getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, javaClass).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "session").setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active)).setContentText("Tap to stop sharing and control")
            .setContentIntent(stop).setOngoing(true).build()
        val audio = if (task.isEmpty()) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        startForeground(1, note, (if (projection != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or audio)
        microphone = if (task.isEmpty()) SessionMicrophone(
            record = { enabled, applied -> peer?.setRecording(enabled, applied) },
            status = { if (active === this) MainActivity.update(getString(it)) }
        ) else null
        current.value = this
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            // On a TV, start over whatever is playing rather than going Home.
            if (!tv) check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            peer = SkydivePeer(this, task, projection, captureSize()).also { it.start() }
            main.postDelayed(deadline, handshake.toLong())
            main.postDelayed({ end(getString(R.string.pill_timeout), timedOut = true) },
                transport.getLong("skydiveCallMs"))
        } catch (_: Exception) { end("Could not start screen sharing. Check app control and try again.") }
        return START_NOT_STICKY
    }

    fun connected(voice: Boolean) {
        if (active !== this) return
        main.removeCallbacks(deadline)
        controls?.connected(voice)
        if (voice) microphone?.connect() else MainActivity.update(getString(R.string.working))
        observe()
        Log.i("Joyride", "Connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (active === this) microphone?.mute(value)
    }

    private fun captureSize() = SkydiveVideo.captureSize(screen.width(), screen.height())

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized) observe()
    }

    fun observe() {
        if (active !== this) return
        val bounds = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
        val resized = bounds != screen
        val next = runCatching { ax.target() }.getOrNull()
        if (!resized && target == next) return
        if (resized) {
            // The gesture mapper shares this Rect. Invalidate old coordinates even
            // when the same app and focused view survive rotation.
            screen.set(bounds)
            w = 0
            h = 0
            peer?.resize(captureSize())
        }
        controls?.targetChanged(next != null)
        Log.i("Joyride", "Target window: " + (next?.app ?: "none"))
        target = next
        interruptInput()
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
    }

    fun frame(epoch: Long, stamp: Long, width: Int, height: Int): Boolean {
        if (active !== this || epoch != generation || epoch < 0) return false
        // The encoder can still have a picture from the previous orientation queued.
        if ((width > height) != (screen.width() > screen.height())) return false
        if (w != 0 && (w != width || h != height)) {
            end("Video resolution changed")
            return false
        }
        w = width
        h = height
        if (stamp - secondStart >= 1000) {
            secondStart = stamp
            inSecond = 0
        }
        peak = maxOf(peak, ++inSecond)
        if (++count == 1) Log.i("Joyride", "First picture ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, done: (Boolean) -> Unit) {
        if (active !== this) return done(false)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        val window = target ?: run {
            Log.w("Joyride", "Rejected $method: no controllable window in front")
            return done(false)
        }
        if (p.optLong("input_window", -1) != generation || w == 0) {
            Log.w("Joyride", "Rejected $method: picture is stale (window ${p.optLong("input_window", -1)} vs $generation)")
            return done(false)
        }
        // Shortcuts and typing can start an action without moving the pointer.
        if (method == "press_key" || method == "type_text") controls?.dismissGreeting()
        try {
            when (method) {
                "skydive_label" -> done(controls?.announce(p.getString("text")) == true)
                "skydive_ink" -> done(controls?.draw(p, w, h) == true)
                "type_text" -> done(if (SystemClock.uptimeMillis() < launcherArmed) launchApp(p.getString("text"))
                    else SkydiveEditor.apply(ax, window, p, p.getString("text"))
                        .also { Log.i("Joyride", "Type ${p.getString("text").length} chars -> $it") })
                "press_key" -> done(when (p.getString("key").lowercase().also { Log.i("Joyride", "Key $it") }) {
                    "back","esc","escape","browser_back","browserback","alt+left" ->
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                    "spotlight" -> {
                        // Like Spotlight on a Mac: the next typed text names an app to open.
                        launcherArmed = SystemClock.uptimeMillis() + LAUNCHER_ARMED_MS
                        true
                    }
                    // Only the one Return that would confirm Spotlight; the app is already opening.
                    "return", "enter" -> (SystemClock.uptimeMillis() < launchedUntil).also { if (it) launchedUntil = 0 } ||
                        SkydiveEditor.apply(ax, window, p, null) || dpad(p.getString("key"))
                    else -> SkydiveEditor.apply(ax, window, p, null) || dpad(p.getString("key")) || media(p.getString("key"))
                })
                // TVs ignore touch swipes, so scroll the list under the pointer the way a remote would.
                "skydive_scroll" -> done(scrollItem(window, p))
                // TV apps rarely answer touch, so click the item under the pointer the way a remote would.
                "click" -> if (p.optString("mouse_button") != "right" && clickItem(window, p)) {
                    gesture!!.apply("skydive_cursor", p, w, h) {}
                    done(true)
                } else gesture!!.apply(method, p, w, h, done)
                else -> gesture!!.apply(method, p, w, h, done)
            }
        } catch (e: Exception) {
            Log.w("Joyride", "Rejected $method: ${e.javaClass.simpleName}")
            done(false)
        }
    }

    // Launchable apps, TV launcher entries first; Joyride itself is left out.
    private fun launchable() = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER).flatMap {
        packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(it), 0)
    }.filter { it.activityInfo.packageName != packageName }

    /** Installed app names, for the model's briefing. */
    fun appNames() = launchable().map { it.loadLabel(packageManager).toString().trim() }.filter { it.isNotEmpty() }.distinct()

    /** Opens the installed app whose name best matches [query]; TV launcher entries first. */
    private fun launchApp(query: String): Boolean {
        launcherArmed = 0
        fun norm(s: CharSequence) = s.toString().lowercase().filter { it.isLetterOrDigit() }
        // The model won't press media keys it can't send on a Mac, but it trusts Spotlight: "volume up 3", "mute".
        Regex("""^\s*(?:volume|sound)?\s*(up|down|louder|quieter|mute|unmute)\s*(\d*)\s*$""", RegexOption.IGNORE_CASE)
            .find(query)?.let { m ->
                val audio = getSystemService(android.media.AudioManager::class.java)!!
                val (dir, steps) = when (m.groupValues[1].lowercase()) {
                    "up", "louder" -> android.media.AudioManager.ADJUST_RAISE to (m.groupValues[2].toIntOrNull() ?: 1)
                    "down", "quieter" -> android.media.AudioManager.ADJUST_LOWER to (m.groupValues[2].toIntOrNull() ?: 1)
                    "mute" -> android.media.AudioManager.ADJUST_MUTE to 1
                    else -> android.media.AudioManager.ADJUST_UNMUTE to 1
                }
                repeat(steps.coerceIn(1, 20)) {
                    audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, dir, android.media.AudioManager.FLAG_SHOW_UI)
                }
                launchedUntil = SystemClock.uptimeMillis() + 3_000
                Log.i("Joyride", "Volume: \"$query\"")
                return true
            }
        val want = norm(query)
        if (want in setOf("play", "resume", "pause") && media(want)) {
            launchedUntil = SystemClock.uptimeMillis() + 3_000
            return true
        }
        if (want.isEmpty()) return false
        val apps = launchable().map { it to norm(it.loadLabel(packageManager)) }
        val match = apps.firstOrNull { it.second == want } ?: apps.firstOrNull { it.second.startsWith(want) }
            ?: apps.firstOrNull { it.second.isNotEmpty() && (want in it.second || it.second in want) }
        if (match == null) {
            controls?.announce("No app named $query")
            Log.i("Joyride", "Launch: no app matches \"$query\"")
            return false
        }
        val info = match.first.activityInfo
        ax.startActivity(Intent(Intent.ACTION_MAIN).setClassName(info.packageName, info.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        launchedUntil = SystemClock.uptimeMillis() + 3_000
        Log.i("Joyride", "Launch: \"$query\" -> ${info.packageName}")
        return true
    }

    /** Clicks (or focuses and selects) the deepest actionable item under the picture point. */
    private fun clickItem(window: SkydiveWindows.Target, p: JSONObject): Boolean {
        val x = p.optInt("x", -1) * screen.width() / w + screen.left
        val y = p.optInt("y", -1) * screen.height() / h + screen.top
        val root = ax.windows.firstOrNull { it.id == window.id }?.root ?: return false
        var clickable: AccessibilityNodeInfo? = null
        var focusable: AccessibilityNodeInfo? = null
        val bounds = Rect()
        val pending = ArrayDeque(listOf(root))
        var budget = 3000 // Bound the walk on huge trees; children are only visited inside the point.
        while (pending.isNotEmpty() && budget-- > 0) {
            val node = pending.removeFirst()
            node.getBoundsInScreen(bounds)
            if (!node.isVisibleToUser || !bounds.contains(x, y)) continue
            // Breadth-first, so a later match is at least as deep as an earlier one.
            if (node.isEnabled && node.isClickable) clickable = node
            if (node.isEnabled && node.isFocusable) focusable = node
            for (i in 0 until node.childCount) node.getChild(i)?.let(pending::addLast)
        }
        val item = clickable ?: focusable ?: return false
        if (item.isFocusable && !item.isFocused) item.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val ok = (item.isClickable && item.performAction(AccessibilityNodeInfo.ACTION_CLICK)) ||
            (item.isFocusable && ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER))
        Log.i("Joyride", "Click item ${item.className} ${item.viewIdResourceName ?: ""} at $x,$y -> $ok")
        return ok
    }

    /**
     * Scrolls the deepest scrollable list under the pointer, or moves the D-pad focus that way.
     * Positive deltas move the content down or right, like the touch swipe used on phones.
     */
    private fun scrollItem(window: SkydiveWindows.Target, p: JSONObject): Boolean {
        val dx = p.optInt("dx")
        val dy = p.optInt("dy")
        if (dx == 0 && dy == 0) return true
        val vertical = Math.abs(dy) >= Math.abs(dx)
        val x = p.optInt("x", -1) * screen.width() / w + screen.left
        val y = p.optInt("y", -1) * screen.height() / h + screen.top
        val root = ax.windows.firstOrNull { it.id == window.id }?.root
        var list: AccessibilityNodeInfo? = null
        val bounds = Rect()
        val pending = ArrayDeque(listOfNotNull(root))
        var budget = 3000
        while (pending.isNotEmpty() && budget-- > 0) {
            val node = pending.removeFirst()
            node.getBoundsInScreen(bounds)
            if (!node.isVisibleToUser || !bounds.contains(x, y)) continue
            if (node.isScrollable) list = node
            for (i in 0 until node.childCount) node.getChild(i)?.let(pending::addLast)
        }
        // Content moving down means scrolling back toward the top.
        val back = if (vertical) dy > 0 else dx > 0
        val direction = when {
            vertical && back -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
            vertical -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            back -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
            else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
        }
        val scrolled = list?.let { node ->
            if (node.actionList.any { it.id == direction.id }) node.performAction(direction.id)
            else node.performAction(if (back) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } == true
        Log.i("Joyride", "Scroll ${list?.className ?: "nothing"} at $x,$y ${if (vertical) dy else dx} -> $scrolled")
        if (scrolled) return true
        // Focus-driven TV rows: exactly one D-pad step, so the AI can count its way to a target.
        return dpad(if (vertical) (if (back) "up" else "down") else (if (back) "left" else "right"))
    }

    // Play/pause, seeking and volume go to whatever is playing, like a remote's media buttons.
    private fun media(key: String): Boolean {
        val audio = getSystemService(android.media.AudioManager::class.java)!!
        val name = key.lowercase().replace("_", "")
        val volume = when (name) {
            // F10-F12 are a Mac keyboard's mute and volume keys, names the model trusts.
            "volumeup", "audiovolumeup", "f12" -> android.media.AudioManager.ADJUST_RAISE
            "volumedown", "audiovolumedown", "f11" -> android.media.AudioManager.ADJUST_LOWER
            "volumemute", "mute", "audiovolumemute", "f10" -> android.media.AudioManager.ADJUST_TOGGLE_MUTE
            else -> null
        }
        if (volume != null) {
            audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, volume, android.media.AudioManager.FLAG_SHOW_UI)
            return true
        }
        val code = when (name) {
            "space", "playpause", "mediaplaypause", "f8" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            // Not toggles: the model can't tell paused from playing, so a toggle fights the viewer's own Pause.
            "play", "mediaplay", "resume" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause", "mediapause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "fastforward", "mediafastforward" -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            "rewind", "mediarewind" -> KeyEvent.KEYCODE_MEDIA_REWIND
            "nexttrack", "medianexttrack", "medianext", "f9" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previoustrack", "mediaprevioustrack", "mediaprevious", "f7" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return false
        }
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        Log.i("Joyride", "Media key $key")
        return true
    }

    // Outside a text field, arrows and Enter drive the D-pad: TV apps move focus with it.
    private fun dpad(key: String): Boolean = ax.performGlobalAction(when (key.lowercase()) {
        "up" -> AccessibilityService.GLOBAL_ACTION_DPAD_UP
        "down" -> AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
        "left" -> AccessibilityService.GLOBAL_ACTION_DPAD_LEFT
        "right" -> AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT
        "enter", "return" -> AccessibilityService.GLOBAL_ACTION_DPAD_CENTER
        "home" -> AccessibilityService.GLOBAL_ACTION_HOME
        else -> return false
    })

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        unregisterReceiver(locked)
        peer?.close()
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Joyride", "Could not show timeout message", e)
            false
        }
        if (!pillShown) controls?.close()
        StartWidget.refresh(this)
        if (reason == null && count > 0) StartWidget.sessionCompleted(this)
        if (accessDenied) {
            MainActivity.skydiveDenied()
            // We sent the user home for startup. Don't interrupt another app
            // if they moved on while waiting for the server.
            runCatching {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val launcher = packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
                if (launcher != null && ax.target()?.app == launcher) {
                    ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }.onFailure { Log.w("Joyride", "Could not return to Joyride") }
        } else MainActivity.update(reason.orEmpty())
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Joyride", "$message · $count usable frames · peak $peak in one second")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
