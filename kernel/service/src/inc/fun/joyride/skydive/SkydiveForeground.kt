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
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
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
    private var sessionLog: SessionLog? = null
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
    private var keys: SkydiveKeys? = null
    private var peak = 0
    /** The phone speaking for this session, instead of the TV's microphone. */
    internal var phoneAudio: PhoneAudio? = null
        private set
    var connected = false
        private set
    @Volatile var generation = -1L
        private set
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("Screen locked")
    }
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { end(); stopSelf(); return START_NOT_STICKY }
        if (active != null) return START_NOT_STICKY
        val projection = intent?.let { IntentCompat.getParcelableExtra(it, "projection", Intent::class.java) }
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
        // A phone's sound needs no microphone permission here, and the TV may not have a microphone at all.
        phoneAudio = if (intent.getBooleanExtra("phone", false)) ax.phones?.audio else null
        val audio = when {
            phoneAudio != null -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            task.isEmpty() -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else -> 0
        }
        startForeground(1, note, (if (projection != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or audio)
        microphone = if (task.isEmpty()) SessionMicrophone(
            record = { enabled, applied -> peer?.setRecording(enabled, applied) },
            status = { if (active === this) MainActivity.update(getString(it)) }
        ) else null
        current.value = this
        if (tv) sessionLog = SessionLog(this)
        ContextCompat.registerReceiver(this, locked, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            screen = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            if (SkydiveKeys.needed) keys = SkydiveKeys(ax)
            controls = SkydiveOverlays(ax, timing.getJSONObject("overlay").getLong("announcementMs"))
            gesture = SkydiveGesture(ax, screen, controls!!, timing.getJSONObject("input").getLong("skydiveHoldMs"))
            MainActivity.update(getString(R.string.connecting))
            StartWidget.refresh(this)
            // On a TV, start over whatever is playing. But the AI can't use Couchdive's own screen, so leave that one.
            if (!tv || MainActivity.inFront) check(ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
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
        connected = true
        ax.phones?.listening()
        controls?.connected(voice)
        if (voice) microphone?.connect() else MainActivity.update(getString(R.string.working))
        observe()
        Log.i("Couchdive", "Connected in ${SystemClock.elapsedRealtime()-start} ms")
    }

    fun connectionWeak(weak: Boolean) {
        if (active === this) controls?.announce(getString(if (weak) R.string.connection_weak else R.string.connection_back))
    }

    /** Switches a session that's already running over to a phone. */
    internal fun usePhone(audio: PhoneAudio) {
        if (active !== this) return
        phoneAudio = audio
        peer?.usePhone(audio)
        microphone?.mute(false)
    }

    internal fun setMicrophoneMuted(value: Boolean) {
        if (active === this) microphone?.mute(value)
    }

    // TVs send a few screenshots a second, so they can afford the full 1080p the model reads without downscaling.
    private fun captureSize() = SkydiveVideo.captureSize(screen.width(), screen.height(),
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK))
            minOf(1080, minOf(screen.width(), screen.height())) / 2 * 2 else 540)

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
        Log.i("Couchdive", "Target window: " + (next?.app ?: "none"))
        target = next
        interruptInput()
    }

    private var pressedAt = 0L
    /** A real remote press during a session: the viewer is taking over, so drop the AI's queued input. */
    // The service rejects computer.input.nack ("Expected a valid computer-profile event"), so it isn't told.
    fun remotePressed() {
        interruptInput()
        val now = SystemClock.uptimeMillis()
        if (now - pressedAt > 2_000) Log.i("Couchdive", "Viewer pressed a remote key")
        pressedAt = now
    }

    fun interruptInput() {
        generation = if (target == null) -1L else ++serial
        gesture?.cancel()
        peer?.interrupt()
        // The AI can only act on a picture taken since the interruption.
        peer?.refresh()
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
        if (++count == 1) Log.i("Couchdive", "First picture ${w}x$h in ${SystemClock.elapsedRealtime()-start} ms")
        return true
    }

    fun dispatch(method: String, p: JSONObject, reply: (Any?) -> Unit) {
        val done: (Any?) -> Unit = { result -> keys?.afterPresses { reply(result) } ?: reply(result) }
        if (active !== this) return done(false)
        // Only what the AI does to the screen needs new pictures to follow; bubbles, searches and volume don't.
        if (if (method == "skydive_tool") p.optString("name") in setOf("tv_open_app", "tv_app_search")
            else method != "skydive_label" && method != "skydive_ink") peer?.refresh(again = true)
        if (method == "skydive_tool") return tool(p.optString("name"), p.optString("arguments"), done)
        if (method == "drag" && p.optString("phase") == "cancel") {
            gesture?.cancel(p.optLong("gesture_id", -1))
            return done(true)
        }
        observe()
        val window = target ?: run {
            Log.w("Couchdive", "Rejected $method: no controllable window in front")
            return done(false)
        }
        if (p.optLong("input_window", -1) != generation || w == 0) {
            Log.w("Couchdive", "Rejected $method: picture is stale (window ${p.optLong("input_window", -1)} vs $generation)")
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
                        .also { Log.i("Couchdive", "Type ${p.getString("text").length} chars -> $it") })
                "press_key" -> done(when (p.getString("key").lowercase().also { Log.i("Couchdive", "Key $it") }) {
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
            Log.w("Couchdive", "Rejected $method: ${e.javaClass.simpleName}")
            done(false)
        }
    }

    // Launchable apps, TV launcher entries first; Couchdive itself is left out.
    private fun launchable() = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER).flatMap {
        packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(it), 0)
    }.filter { it.activityInfo.packageName != packageName }

    /** Installed app names, for the model's briefing. */
    fun appNames() = launchable().map { it.loadLabel(packageManager).toString().trim() }.filter { it.isNotEmpty() }.distinct()

    /** The installed app whose name best matches [query]; TV launcher entries first. */
    private fun findApp(query: String): android.content.pm.ResolveInfo? {
        fun norm(s: CharSequence) = s.toString().lowercase().filter { it.isLetterOrDigit() }
        val want = norm(query)
        if (want.isEmpty()) return null
        val apps = launchable().map { it to norm(it.loadLabel(packageManager)) }
        return (apps.firstOrNull { it.second == want } ?: apps.firstOrNull { it.second.startsWith(want) }
            ?: apps.firstOrNull { it.second.isNotEmpty() && (want in it.second || it.second in want) })?.first
    }

    // YouTube apps (SmartTube) open a YouTube results link straight to their results; others may take a SEARCH intent.
    private fun searchIntents(pkg: String, query: String) = listOf(
        Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/results?search_query=" +
            android.net.Uri.encode(query))).setPackage(pkg),
        Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra(android.app.SearchManager.QUERY, query))

    /** The explicit search start for [pkg], or null. Targets the activity: its filter may lack the DEFAULT category. */
    private fun searchStart(pkg: String, query: String) = searchIntents(pkg, query).firstNotNullOfOrNull { intent ->
        packageManager.queryIntentActivities(intent, 0).firstOrNull()?.let {
            intent.setClassName(pkg, it.activityInfo.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Installed app names that open their own search results from a query, for the model's briefing. */
    fun searchableNames() = launchable().filter { searchStart(it.activityInfo.packageName, "x") != null }
        .map { it.loadLabel(packageManager).toString().trim() }.filter { it.isNotEmpty() }.distinct()

    /** Opens an app's own search results without its on-screen keyboard. */
    private fun appSearch(app: String, query: String): String {
        val info = findApp(app) ?: return "No installed app matches \"$app\"."
        val pkg = info.activityInfo.packageName
        val label = info.loadLabel(packageManager)
        if (query.isEmpty()) return "Give something to search for."
        val intent = searchStart(pkg, query)
            ?: return "$label has no search shortcut: open it with tv_open_app and use its own search screen."
        ax.startActivity(intent)
        Log.i("Couchdive", "App search: $pkg ${intent.action}")
        return "Asked $label to show its search results for \"$query\". Check the picture: the first result is " +
            "usually highlighted, so press Return to play it or use the arrow keys to pick another."
    }

    /** Opens the installed app whose name best matches [query]; TV launcher entries first. */
    private fun launchApp(query: String, spotlight: Boolean = true): Boolean {
        launcherArmed = 0
        fun norm(s: CharSequence) = s.toString().lowercase().filter { it.isLetterOrDigit() }
        val want = norm(query)
        if (spotlight) {
            // Spotlight also takes "volume up 3", "mute", "play" and "pause", in case the model skips the tools.
            val m = Regex("""^\s*(?:volume|sound)?\s*(up|down|louder|quieter|mute|unmute)\s*(\d*)\s*$""",
                RegexOption.IGNORE_CASE).find(query)
            if ((m != null && volume(m.groupValues[1].lowercase(), m.groupValues[2].toIntOrNull() ?: 1)) ||
                (want in setOf("play", "resume", "pause") && media(want))) {
                launchedUntil = SystemClock.uptimeMillis() + 3_000
                return true
            }
        }
        if (want.isEmpty()) return false
        val match = findApp(query)
        if (match == null) {
            controls?.announce("No app named $query")
            Log.i("Couchdive", "Launch: no app matches \"$query\"")
            return false
        }
        val info = match.activityInfo
        ax.startActivity(Intent(Intent.ACTION_MAIN).setClassName(info.packageName, info.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        // Only Spotlight is followed by a Return that would press Select in the app.
        if (spotlight) launchedUntil = SystemClock.uptimeMillis() + 3_000
        Log.i("Couchdive", "Launch: \"$query\" -> ${info.packageName}")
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
            (item.isFocusable && press(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER))
        Log.i("Couchdive", "Click item ${item.className} ${item.viewIdResourceName ?: ""} at $x,$y -> $ok")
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
        Log.i("Couchdive", "Scroll ${list?.className ?: "nothing"} at $x,$y ${if (vertical) dy else dx} -> $scrolled")
        if (scrolled) return true
        // Focus-driven TV rows: exactly one D-pad step, so the AI can count its way to a target.
        return dpad(if (vertical) (if (back) "up" else "down") else (if (back) "left" else "right"))
    }

    // Play/pause, seeking and volume go to whatever is playing, like a remote's media buttons.
    private fun volume(direction: String, steps: Int): Boolean {
        val adjust = when (direction) {
            "up", "louder" -> android.media.AudioManager.ADJUST_RAISE
            "down", "quieter" -> android.media.AudioManager.ADJUST_LOWER
            "mute" -> android.media.AudioManager.ADJUST_MUTE
            "unmute" -> android.media.AudioManager.ADJUST_UNMUTE
            else -> return false
        }
        val audio = getSystemService(android.media.AudioManager::class.java)!!
        val count = if (adjust == android.media.AudioManager.ADJUST_RAISE || adjust == android.media.AudioManager.ADJUST_LOWER)
            steps.coerceIn(1, 20) else 1
        repeat(count) {
            audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, adjust, android.media.AudioManager.FLAG_SHOW_UI)
        }
        Log.i("Couchdive", "Volume $direction x$count")
        return true
    }

    /** Answers the TV session's tools (declared in [SkydiveSignaling.tvTools]) with text for the model. */
    private fun tool(name: String, arguments: String, done: (Any?) -> Unit) {
        val args = runCatching { JSONObject(arguments) }.getOrElse { JSONObject() }
        Log.i("Couchdive", "Tool $name ${args.keys().asSequence().toList()}")
        // A failing tool must never take the session (or the app) down with it.
        done(try { when (name) {
            "tv_volume" -> {
                val direction = args.optString("direction").trim().lowercase()
                val steps = args.optInt("steps", 1).coerceIn(1, 20)
                if (!volume(direction, steps)) "Unknown direction \"$direction\". Use up, down, mute or unmute."
                else if (direction == "up" || direction == "down") "Volume turned $direction by $steps steps."
                else "Volume ${direction}d."
            }
            "tv_media" -> when (val action = args.optString("action").trim()) {
                "now_playing" -> SkydiveMedia.nowPlaying(this)
                "seek_to", "skip" -> SkydiveMedia.seek(this, args.getInt("seconds"), relative = action == "skip")
                else -> if (action.isNotEmpty() && media(action)) "Sent $action."
                    else "Unknown action \"$action\". Use play, pause, next, previous, fast_forward, rewind, " +
                        "now_playing, seek_to or skip."
            }
            "tv_open_app" -> args.optString("name").trim().let {
                if (launchApp(it, spotlight = false)) "Opened $it." else "No installed app matches \"$it\"."
            }
            "tv_read_screen" -> {
                // Answer once the fresh picture has had time to reach the AI.
                peer?.refresh(0)
                val text = readScreen()
                Log.i("Couchdive", "Tool $name -> ${text.length} chars and a fresh picture")
                main.postDelayed({ done(text) }, 800)
                return
            }
            "tv_app_search" -> appSearch(args.optString("app").trim(), args.optString("query").trim())
            "web_search", "live_web_search" -> return webSearch(args.optString("query").trim(), name == "live_web_search", done)
            else -> "Unknown tool $name."
        } } catch (e: Exception) {
            Log.w("Couchdive", "Tool $name failed: ${e.javaClass.simpleName}")
            "The tool failed."
        }.also { Log.i("Couchdive", "Tool $name -> ${it.lineSequence().first().take(80)}") })
    }

    private fun webSearch(query: String, live: Boolean, done: (Any?) -> Unit) {
        if (query.isEmpty()) return done("Give a query to search for.")
        val main = Handler(Looper.getMainLooper())
        Log.i("Couchdive", "Search \"${query.take(120)}\"" + if (SkydiveSearch.fast(this)) " fast" else "")
        val status = "Searching the web..."
        controls?.working(status)
        Thread {
            val answer = try {
                SkydiveSearch.run(inc.`fun`.joyride.ChatLogin(this), query, SkydiveSearch.fast(this), live).also { Log.i("Couchdive", "Search answered ${it.length} chars" + if (live) " (live)" else " (cached)") }
            } catch (e: Exception) {
                Log.w("Couchdive", "Search failed: ${e.javaClass.simpleName} ${e.message.orEmpty().take(400)}")
                "The web search failed."
            }
            main.post { controls?.workDone(status); done(answer) }
        }.start()
    }

    /** The app's readable text, top to bottom, with the remote's highlight marked. Password fields are left out. */
    private fun readScreen(): String {
        val root = ax.rootInActiveWindow ?: return "Nothing on screen can be read."
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        val lines = ArrayList<String>()
        var size = 0
        fun walk(node: AccessibilityNodeInfo, highlighted: Boolean, depth: Int) {
            if (size > 3000 || depth > 40 || !node.isVisibleToUser) return
            val mark = highlighted || node == focus
            if (!node.isPassword) {
                val text = listOfNotNull(node.text, node.contentDescription).map { it.toString().trim() }
                    .filter { it.isNotEmpty() }.distinct().joinToString(" · ").take(120)
                if (text.isNotEmpty()) {
                    val line = (if (mark) "> " else "") + text
                    if (lines.lastOrNull() != line) { lines += line; size += line.length }
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, mark, depth + 1) }
        }
        walk(root, false, 0)
        val highlighted = lines.filter { it.startsWith("> ") }.joinToString(" · ") { it.removePrefix("> ") }
        return "App: ${root.packageName}\nHighlighted: ${highlighted.ifEmpty { "nothing readable" }}\n" +
            "Readable text in the app's order (> marks the highlighted item):\n" + lines.joinToString("\n")
    }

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
            "next", "nexttrack", "medianexttrack", "medianext", "f9" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "previoustrack", "mediaprevioustrack", "mediaprevious", "f7" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return false
        }
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
        Log.i("Couchdive", "Media key $key")
        return true
    }

    // Outside a text field, arrows and Enter drive the D-pad: TV apps move focus with it.
    private fun dpad(key: String): Boolean = press(when (key.lowercase()) {
        "up" -> AccessibilityService.GLOBAL_ACTION_DPAD_UP
        "down" -> AccessibilityService.GLOBAL_ACTION_DPAD_DOWN
        "left" -> AccessibilityService.GLOBAL_ACTION_DPAD_LEFT
        "right" -> AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT
        "enter", "return" -> AccessibilityService.GLOBAL_ACTION_DPAD_CENTER
        "home" -> AccessibilityService.GLOBAL_ACTION_HOME
        else -> return false
    })
    private fun press(action: Int) = if (action == AccessibilityService.GLOBAL_ACTION_HOME) ax.performGlobalAction(action)
        else keys?.press(action) ?: ax.performGlobalAction(action)

    fun end(reason: String? = null, timedOut: Boolean = false, accessDenied: Boolean = false) {
        if (active !== this) return
        current.value = null
        ax.clearBinding()
        generation = -1
        main.removeCallbacksAndMessages(null)
        gesture?.cancel()
        keys?.close()
        unregisterReceiver(locked)
        peer?.close()
        val pillShown = try {
            timedOut && reason != null && controls?.showEndPill(reason) == true
        } catch (e: RuntimeException) {
            Log.w("Couchdive", "Could not show timeout message", e)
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
            }.onFailure { Log.w("Couchdive", "Could not return to Couchdive") }
        } else MainActivity.update(reason.orEmpty())
        ax.phones?.ended(reason)
        val message = reason ?: "Session ended"
        if (reason != null && !pillShown && !accessDenied) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        Log.i("Couchdive", "$message · $count usable frames · peak $peak in one second")
        // Give it a moment to save the line above.
        sessionLog?.let { main.postDelayed(it::close, 500) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    override fun onDestroy() { end(); super.onDestroy() }
}
