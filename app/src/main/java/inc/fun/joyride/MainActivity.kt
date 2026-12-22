package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.skydive.MediaListener
import inc.`fun`.joyride.skydive.PhoneServer
import inc.`fun`.joyride.skydive.SkydiveChip
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveKeys
import inc.`fun`.joyride.skydive.SkydiveSearch
import inc.`fun`.joyride.skydive.SkydiveVideoPictures
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.ConnectException
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    private val login by lazy { ChatLogin(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val tv by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = object : OnBackPressedCallback(false) { override fun handleOnBackPressed() = goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var awaitingLogin = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    // Set while a setup page is open from Settings, to go back there afterwards.
    private var returnTo: Page? = null
    private var settingsRow = -1
    private var micCheck: MicCheck? = null
    private var micState = SpeechMeter.State.LISTENING
    private var micDenied = false
    private enum class ChipStep { INTRO, WAITING, NO_ADB, DENIED, FAILED }
    private var chipStep = ChipStep.INTRO
    private var accessDenied = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        onBackPressedDispatcher.addCallback(this, back)
        unwrapped = state?.getBoolean("unwrapped") == true
        awaitingLogin = state?.getBoolean("awaitingLogin") ?: signing
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        returnTo = state?.getString("returnTo")?.let(Page::valueOf)
        pendingStart = state?.getBoolean("pendingStart") == true
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        accessDenied = state?.getBoolean("accessDenied") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            !login.signedIn -> Page.SIGN_IN
            !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putString("accessStep", accessStep.name)
        out.putString("returnTo", returnTo?.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        if (next == Page.HOME || next == Page.SETTINGS) returnTo = null
        if (next == Page.HOME) settingsRow = -1
        stopMicCheck()
        if (next == Page.PHONE) openPairing() else closePairing()
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            // Dragging the tear needs a touchscreen, so start with the package already open.
            Page.WELCOME -> WelcomeView(this, opened = true) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::signIn, {}, step = step(next))
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip, step = step(next))
            Page.MICROPHONE -> SetupView(this, false, ::goBack, ::advance, {}, LevelView(this), step(next))
            Page.BUTTON -> SetupView(this, false, ::goBack, ::advance, {}, keyCap(SkydiveWindows.remoteKeyName(this)), step(next))
            Page.VIDEO -> SettingsView(this, getString(R.string.video_question), ::goBack, step = step(next))
            Page.KEYS -> SetupView(this, true, ::goBack, ::advance, {}, step = step(next))
            Page.CHIP -> SetupView(this, true, ::goBack, ::advance, {}, step = step(next))
            Page.PHONE -> SetupView(this, false, ::goBack, ::advance, {}, pairing?.takeIf { it.url != null }?.let {
                QrPairView(this, getString(R.string.phone_code_get), it.appUrl, getString(R.string.phone_code_connect), it.url!!) }, step(next))
            Page.SETTINGS -> SettingsView(this, getString(R.string.settings), ::goBack, settingsRow) { settingsRow = it }
            Page.HOME -> HomeView(this, {
                if (live) SkydiveForeground.active?.end() else startVoice()
            }, ::options)
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        // Give the remote's D-pad somewhere to start on every page.
        screen.post { if (!screen.hasFocus()) screen.restoreDefaultFocus() }
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        back.isEnabled = next != Page.WELCOME && next != Page.HOME
        refresh()
    }

    private fun setupPages() = setupPages(tv, setup.getBoolean("hardware_checked", false), SkydiveKeys.needed)

    private fun step(page: Page): String {
        val pages = setupPages()
        return if (returnTo != null || pendingStart || pages.size <= 2) "" else getString(R.string.setup_step, pages.indexOf(stepOf(page)) + 1, pages.size)
    }

    /** Leaves a finished or skipped setup page for wherever comes next. */
    private fun advance() {
        accessStep = AccessStep.INTRO
        returnTo?.let { return show(it) }
        if (pendingStart || setup.getBoolean("finished", false)) return finishSetup()
        val pages = setupPages()
        val next = pages.getOrNull(pages.indexOf(stepOf(page)) + 1)
        if (next != null) return show(next)
        if (tv) setup.edit().putBoolean("hardware_checked", true).apply()
        finishSetup()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> {
                loginJob?.cancel()
                unwrapped = true
                show(Page.WELCOME)
            }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return advance()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else show(returnTo ?: Page.SIGN_IN)
                }
            }
            Page.KEYS, Page.MICROPHONE, Page.BUTTON, Page.VIDEO -> {
                chipStep = ChipStep.INTRO
                show(returnTo ?: setupPages().let { it[(it.indexOf(page) - 1).coerceAtLeast(0)] })
            }
            Page.CHIP -> {
                chipStep = ChipStep.INTRO
                show(Page.VIDEO)
            }
            Page.PHONE -> show(returnTo ?: Page.MICROPHONE)
            Page.SETTINGS -> show(Page.HOME)
            Page.WELCOME, Page.HOME -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            accessDenied = true
            widgetStart = false
            pendingStart = false
            controlsWait.deadline = 0L
            awaitingLogin = false
            signInError = null
            offerWidget = false
        }
        if (page == Page.SIGN_IN && awaitingLogin && login.signedIn) {
            awaitingLogin = false
            return show(Page.ACCESS)
        }
        if (page != Page.WELCOME && page != Page.SIGN_IN && !login.signedIn && !live) {
            pendingStart = false
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return advance()
        when (val view = current) {
            is SettingsView -> view.show(if (page == Page.VIDEO) videoChoices() else settings())
            is SetupView -> if (page == Page.MICROPHONE) showMicrophone(view)
            else if (page == Page.BUTTON) showButton(view)
            else if (page == Page.CHIP) showChip(view)
            else if (page == Page.KEYS) showKeys(view)
            else if (page == Page.PHONE) showPhone(view)
            else if (page == Page.SIGN_IN) {
                val title = "I'm powered by ChatGPT"
                val code = deviceCode
                if (signing && code != null) view.showCode("Sign in on your phone", code.first, code.second)
                else if (signing) view.show(title, getString(R.string.sharing_notice), "Getting a sign-in code…", busy = true)
                else view.show(title,
                    signInError ?: getString(R.string.sharing_notice),
                    if (login.signedIn) "Continue" else "Sign in with ChatGPT")
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO && tv)
                    view.show(getString(R.string.tv_access_title), getString(R.string.tv_access_help, controls, packageName),
                        getString(R.string.open_accessibility), canSkip = true)
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                else view.show(title, getString(R.string.enable_controls, controls),
                    "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if ((accessDenied || awaitingLogin) && !live) {
                    if (signing || (accessDenied && (!awaitingLogin || signInError != null))) {
                        return view.showAccount(signing, false, false, signInError, ::signIn)
                    }
                    message = signInError.orEmpty()
                    awaitingLogin = false
                    accessDenied = false
                }
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> requestVoicePermissions()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!tv && !widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
            }
        }
    }

    /** Starts over on the sign-in page, which has room for the QR code. */
    private fun switchAccount() {
        accessDenied = false
        login.signOut()
        setup.edit().remove("finished").apply()
        show(Page.SIGN_IN)
        signIn()
    }

    private fun signIn() {
        if (page == Page.HOME) return switchAccount()
        if (login.signedIn) return show(Page.ACCESS)
        awaitingLogin = true
        if (signing) return
        signing = true
        signInError = null
        refresh()
        val auth = login
        loginJob = loginScope.launch {
            val failure = runCatching {
                auth.deviceLogin { url, code ->
                    withContext(Dispatchers.Main) {
                        deviceCode = url to code
                        visible.value?.refresh()
                    }
                }
            }.exceptionOrNull()
            withContext(NonCancellable + Dispatchers.Main) {
                signing = false
                deviceCode = null
                signInError = when (failure) {
                    null, is CancellationException -> null
                    is UnknownHostException -> "Couldn’t reach OpenAI. Check your connection and try again."
                    is java.net.SocketTimeoutException ->
                        if (failure.message == "Sign-in code expired") "The sign-in code expired. Try again."
                        else "Sign-in timed out. Try again."
                    is ChatLogin.ExchangeFailed -> "OpenAI couldn’t complete sign-in (HTTP ${failure.status}). Try again."
                    else -> "Sign-in didn’t finish. Try again."
                }
                if (signInError != null) android.util.Log.w("Couchdive", "Sign-in failed: " + failure!!.javaClass.simpleName)
                visible.value?.let { if (it.page == Page.SIGN_IN) it.show(Page.SIGN_IN, rebuild = true) else it.refresh() }
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Couchdive, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return advance()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            accessStep = AccessStep.GUIDE
            if (tv) return refresh()
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)),
                Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        if (!pendingStart) return advance()
        pendingStart = false
        finishSetup()
    }

    private fun showMicrophone(view: SetupView) {
        val microphones = MicCheck.microphones(this)
        val allowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (microphones.isEmpty()) {
            stopMicCheck()
            return view.ask(getString(R.string.mic_missing), getString(R.string.mic_missing_help),
                getString(R.string.phone_use), { show(Page.PHONE) }, getString(R.string.mic_check_again), ::refresh)
        }
        if (!allowed) return view.ask(getString(R.string.mic_allow_title), getString(R.string.mic_allow_help),
            getString(if (micDenied) R.string.open_app_info else R.string.mic_allow), {
                if (micDenied) openAppInfo() else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE_CHECK)
            }, getString(R.string.skip), ::advance)
        if (micCheck == null && visible.value === this && !live) micCheck = MicCheck { state, level ->
            ((current as? SetupView)?.art as? LevelView)?.setLevel(level)
            if (state != micState) {
                micState = state
                refresh()
            }
        }
        val source = microphones.joinToString(" or ")
        when (micState) {
            SpeechMeter.State.LISTENING -> view.ask(getString(R.string.mic_say), getString(R.string.mic_say_help, source),
                getString(R.string.next), ::advance, getString(R.string.phone_use), { show(Page.PHONE) })
            SpeechMeter.State.HEARD -> view.ask(getString(R.string.mic_heard), getString(R.string.mic_heard_help, source),
                getString(R.string.next), ::advance, getString(R.string.phone_use), { show(Page.PHONE) })
            SpeechMeter.State.SILENT -> view.ask(getString(R.string.mic_silent), getString(R.string.mic_silent_help),
                getString(R.string.next), ::advance, getString(R.string.phone_use), { show(Page.PHONE) })
        }
    }

    private var pairing: PairingPage? = null

    /** Serves the QR code's page, then shows the code. */
    private fun openPairing() {
        if (pairing != null) return
        SkydiveWindows.instance?.openToPhones(true) ?: return
        val page = PairingPage(applicationContext, PairingPage.address(this) ?: return)
        pairing = page
        Thread {
            val failure = runCatching { page.open() }.exceptionOrNull()
            main.post {
                if (failure != null) android.util.Log.w("Couchdive", "Pairing page failed: ${failure.javaClass.simpleName}")
                if (pairing === page && this.page == Page.PHONE) show(Page.PHONE, rebuild = true)
            }
        }.start()
    }

    private fun closePairing() {
        val open = pairing ?: return
        pairing = null
        open.close()
        if (PhoneServer.phone(this) == null) SkydiveWindows.instance?.openToPhones(false)
    }

    private fun showPhone(view: SetupView) {
        val phone = PhoneServer.phone(this)
        when {
            phone != null -> view.ask(getString(R.string.phone_paired, phone), getString(R.string.phone_paired_help),
                getString(R.string.next), ::advance, getString(R.string.phone_forget_all), {
                    closePairing()
                    SkydiveWindows.instance?.openToPhones(false)
                    PhoneServer.forgetPhones(this)
                    show(Page.PHONE, rebuild = true)
                })
            !connected -> view.ask(getString(R.string.phone_scan), getString(R.string.phone_needs_controls, getString(R.string.controls_name)),
                getString(R.string.skip), ::advance)
            pairing == null -> view.ask(getString(R.string.phone_scan), getString(R.string.phone_needs_network),
                getString(R.string.mic_check_again), { show(Page.PHONE, rebuild = true) }, getString(R.string.skip), ::advance)
            else -> view.ask(getString(R.string.phone_scan), getString(R.string.phone_scan_help),
                getString(R.string.skip), ::advance)
        }
    }

    private fun stopMicCheck() {
        micCheck?.stop()
        micCheck = null
        micState = SpeechMeter.State.LISTENING
    }

    private fun showButton(view: SetupView) {
        val code = SkydiveWindows.remoteKey(this)
        val name = SkydiveWindows.remoteKeyName(this)
        // Android knows which keys the attached remotes can send, though a TV can list more than its remote has.
        val missing = code != KeyEvent.KEYCODE_UNKNOWN && !KeyCharacterMap.deviceHasKey(code)
        view.ask(getString(R.string.button_title), when {
            code == KeyEvent.KEYCODE_UNKNOWN -> getString(R.string.button_off_help)
            missing -> getString(R.string.button_missing_help, name)
            else -> getString(R.string.button_help, name)
        }, getString(R.string.next), ::advance, getString(R.string.button_choose), ::pickRemoteButton)
    }

    /** How the AI sees what's playing. The capture chip can only be picked where the TV has it. */
    private fun videoChoices(): List<Setting> {
        val chip = SkydiveChip.enabled(this)
        fun row(choice: SkydiveVideoPictures.Choice, help: Int) = Setting(getString(choiceName(choice)), getString(help),
            chosen = !chip && choice == SkydiveVideoPictures.choice(this)) {
            // Also clears up after a chip that was allowed but didn't work.
            if (SkydiveChip.supported) SkydiveChip.turnOff(this)
            SkydiveVideoPictures.setChoice(this, choice)
            advance()
        }
        return listOf(
            Setting(getString(R.string.video_question_help)),
            row(SkydiveVideoPictures.Choice.AUTOMATIC, R.string.pictures_automatic_help),
            Setting(getString(R.string.capture_chip), getString(when {
                chip -> R.string.capture_chip_on
                SkydiveChip.supported -> R.string.capture_chip_help
                else -> R.string.capture_chip_missing
            }), chosen = chip, enabled = SkydiveChip.supported) {
                chipStep = ChipStep.INTRO
                show(Page.CHIP)
            },
            row(SkydiveVideoPictures.Choice.LIVE, R.string.pictures_live_help),
            row(SkydiveVideoPictures.Choice.SMOOTH, R.string.pictures_still_help))
    }

    private fun choiceName(choice: SkydiveVideoPictures.Choice) = when (choice) {
        SkydiveVideoPictures.Choice.AUTOMATIC -> R.string.pictures_automatic
        SkydiveVideoPictures.Choice.LIVE -> R.string.pictures_live
        SkydiveVideoPictures.Choice.SMOOTH -> R.string.pictures_still
    }

    private fun showChip(view: SetupView) {
        if (SkydiveChip.enabled(this)) return view.ask(getString(R.string.chip_on_title), getString(R.string.chip_on_help),
            getString(R.string.next), ::advance)
        askForDebugging(view, R.string.chip_title, R.string.chip_help, getString(R.string.chip_other), ::goBack)
    }

    /** Before Android 13, only debugging access can press the remote's buttons. */
    private fun showKeys(view: SetupView) {
        if (SkydiveKeys.enabled(this)) return view.ask(getString(R.string.keys_on_title), getString(R.string.keys_on_help),
            getString(R.string.next), ::advance, getString(R.string.keys_turn_off), {
                SkydiveKeys.turnOff(this)
                refresh()
            })
        askForDebugging(view, R.string.keys_title, R.string.keys_help, getString(R.string.skip), ::advance)
    }

    private fun askForDebugging(view: SetupView, title: Int, help: Int, other: String, otherwise: () -> Unit) {
        when (chipStep) {
            ChipStep.INTRO -> view.ask(getString(title), getString(help),
                getString(R.string.chip_turn_on), ::allowDebugging, other, otherwise)
            ChipStep.WAITING -> view.ask(getString(title), getString(R.string.chip_waiting_help),
                getString(R.string.chip_waiting), {}, busy = true)
            ChipStep.NO_ADB -> view.ask(getString(R.string.chip_no_adb_title), getString(R.string.chip_no_adb_help),
                getString(R.string.chip_open_settings), ::openDeveloperSettings, other, otherwise)
            ChipStep.DENIED -> view.ask(getString(R.string.chip_denied_title), getString(R.string.chip_waiting_help),
                getString(R.string.chip_try_again), ::allowDebugging, other, otherwise)
            ChipStep.FAILED -> view.ask(getString(R.string.chip_failed_title), getString(R.string.chip_failed_help),
                getString(R.string.chip_try_again), ::allowDebugging, other, otherwise)
        }
    }

    /** For the capture chip or button presses, whichever page is open. */
    private fun allowDebugging() {
        val opened = page
        chipStep = ChipStep.WAITING
        refresh()
        Thread {
            val failure = if (opened == Page.KEYS) SkydiveKeys.turnOn(applicationContext) else SkydiveChip.turnOn(applicationContext)
            main.post {
                // They left the page in the meantime.
                if (chipStep != ChipStep.WAITING || page != opened) return@post if (opened == Page.KEYS)
                    SkydiveKeys.turnOff(applicationContext) else SkydiveChip.turnOff(applicationContext)
                chipStep = when (failure) {
                    null -> ChipStep.INTRO
                    is ConnectException -> ChipStep.NO_ADB
                    is SkydiveChip.NoPicture -> ChipStep.FAILED
                    else -> ChipStep.DENIED
                }
                refresh()
            }
        }.start()
    }

    /** Developer options, or the page with the build number that unlocks them. */
    private fun openDeveloperSettings() {
        val unlocked = Settings.Global.getInt(contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
        open(if (unlocked) Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS else Settings.ACTION_DEVICE_INFO_SETTINGS,
            getString(R.string.chip_no_adb_help))
        chipStep = ChipStep.INTRO
    }

    /** Opens a Settings screen, or explains what to do on TVs that don't have it. */
    private fun open(action: String, otherwise: String) {
        try { startActivity(Intent(action)) }
        catch (_: ActivityNotFoundException) {
            dialog = AlertDialog.Builder(this).setMessage(otherwise).setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun openFromSettings(next: Page) {
        returnTo = Page.SETTINGS
        accessStep = AccessStep.INTRO
        show(next)
    }

    private fun settings(): List<Setting> = buildList {
        fun onOff(on: Boolean) = getString(if (on) R.string.on else R.string.off)
        if (tv) {
            add(Setting(getString(R.string.settings_voice)))
            add(Setting(getString(R.string.settings_microphone),
                MicCheck.microphones(this@MainActivity).joinToString().replaceFirstChar(Char::uppercase)
                    .ifEmpty { getString(R.string.mic_missing) }) { openFromSettings(Page.MICROPHONE) })
            add(Setting(getString(R.string.phone_setting), PhoneServer.phone(this@MainActivity) ?: getString(R.string.phone_setting_help))
                { openFromSettings(Page.PHONE) })
            add(Setting(getString(R.string.settings_button), SkydiveWindows.remoteKeyName(this@MainActivity), action = ::pickRemoteButton))
            if (SkydiveKeys.needed) add(Setting(getString(R.string.keys_setting), onOff(SkydiveKeys.enabled(this@MainActivity)))
                { openFromSettings(Page.KEYS) })
            add(Setting(getString(R.string.settings_video)))
            add(Setting(getString(R.string.video_pictures_title), getString(
                if (SkydiveChip.enabled(this@MainActivity)) R.string.capture_chip
                else choiceName(SkydiveVideoPictures.choice(this@MainActivity)))) { openFromSettings(Page.VIDEO) })
            add(Setting(getString(R.string.settings_tools)))
            val fast = SkydiveSearch.fast(this@MainActivity)
            add(Setting(getString(R.string.fast_search), getString(if (fast) R.string.fast_search_on else R.string.fast_search_off)) {
                SkydiveSearch.setFast(this@MainActivity, !fast)
                refresh()
            })
            add(Setting(getString(R.string.now_playing), getString(R.string.now_playing_help, onOff(
                getSystemService(NotificationManager::class.java)!!.isNotificationListenerAccessGranted(
                    ComponentName(this@MainActivity, MediaListener::class.java))))) {
                open(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, getString(R.string.now_playing_adb, packageName))
            })
        } else {
            add(Setting(getString(R.string.settings_shortcuts)))
            add(Setting(getString(R.string.add_widget), action = ::addWidget))
            add(Setting(getString(R.string.add_tile), action = ::addTile))
        }
        add(Setting(getString(R.string.settings_app)))
        add(Setting(getString(R.string.controls_name), onOff(controlsEnabled)) { openFromSettings(Page.ACCESS) })
        if (tv) {
            add(Setting(getString(R.string.about_tv), getString(R.string.about_tv_help)) {
                dialog = AlertDialog.Builder(this@MainActivity).setTitle(R.string.about_tv)
                    .setMessage(hardwareReport(this@MainActivity)).setPositiveButton(android.R.string.ok, null).show()
            })
            add(Setting(getString(R.string.setup_again), getString(R.string.setup_again_help)) {
                setup.edit().remove("finished").remove("hardware_checked").apply()
                show(Page.ACCESS)
            })
        } else if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) add(Setting(getString(R.string.replay_setup)) {
            unwrapped = false
            show(Page.WELCOME)
        })
        add(Setting(getString(R.string.settings_account)))
        if (!accessDenied) add(Setting(getString(R.string.switch_account)) { switchAccount() })
        add(Setting(getString(R.string.sign_out)) {
            accessDenied = false
            awaitingLogin = false
            login.signOut()
            setup.edit().remove("finished").apply()
            message = ""
            show(Page.SIGN_IN)
        })
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart) startVoice()
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null || Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Learns the remote button that starts and stops Couchdive from the next press. */
    private fun pickRemoteButton() {
        SkydiveWindows.learning = true
        dialog = AlertDialog.Builder(this).setTitle(R.string.remote_button_title).setMessage(R.string.remote_button_help)
            .setNeutralButton(R.string.remote_button_off) { _, _ -> SkydiveWindows.setRemoteKey(this, KeyEvent.KEYCODE_UNKNOWN) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener {
                SkydiveWindows.learning = false
                // The button page draws the chosen button.
                if (page == Page.BUTTON) show(Page.BUTTON, rebuild = true) else refresh()
            }
            .setOnKeyListener { picker, code, event ->
                // Navigation keys work the dialog itself; any other button is the new choice.
                if (code in SkydiveWindows.RESERVED_KEYS) return@setOnKeyListener false
                if (event.action == KeyEvent.ACTION_UP) {
                    SkydiveWindows.setRemoteKey(this, code)
                    picker.dismiss()
                }
                true
            }.show()
    }

    private fun options(anchor: View) {
        if (pendingStart || signing || popup != null) return
        val session = SkydiveForeground.active
        if (session == null) return show(Page.SETTINGS)
        val current = session.muted ?: return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        options.menu.add(if (current) R.string.unmute_microphone else R.string.mute_microphone).setOnMenuItemClickListener {
            session.setMicrophoneMuted(!current)
            true
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || accessDenied || signing || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!login.signedIn) return show(Page.SIGN_IN)
        if (tv && MicCheck.microphones(this).isEmpty() && PhoneServer.phone(this) != null)
            return update(getString(R.string.phone_start_there))
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        else share()
    }

    private fun share() {
        // TVs send screenshots instead of sharing the screen, so skip Android's sharing prompt.
        if (tv) {
            pendingStart = false
            if (!connected) message = getString(R.string.controls_timeout)
            else if (login.signedIn && !live) startForegroundService(Intent(this, SkydiveForeground::class.java).putExtra("task", ""))
            return refresh()
        }
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == MICROPHONE_CHECK) {
            // Android stops asking after a second refusal, so then offer its settings instead.
            micDenied = grants.isNotEmpty() && grants[0] != PackageManager.PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            return refresh()
        }
        if (code != MICROPHONE || !pendingStart) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) share()
        else {
            pendingStart = false
            message = "Allow microphone access to start a voice session."
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != SCREEN || !pendingStart) return
        pendingStart = false
        if (result == RESULT_OK && data != null && login.signedIn && !live) {
            if (!connected) message = getString(R.string.controls_timeout)
            else startForegroundService(Intent(this, SkydiveForeground::class.java)
                .putExtra("projection", data).putExtra("task", ""))
        }
        refresh()
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        if (page == Page.PHONE && pairing == null) show(Page.PHONE, rebuild = true) else refresh()
        if (widgetStart) {
            if (page == Page.SETTINGS) show(Page.HOME)
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                startVoice()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        stopMicCheck()
        closePairing()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private const val MICROPHONE_CHECK = 3
        private val visible = MutableStateFlow<MainActivity?>(null)
        internal val inFront get() = visible.value != null
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ChatGPT sign-in"))

        private var signing = false
        private var deviceCode: Pair<String, String>? = null
        private var loginJob: Job? = null
        private var signInError: String? = null
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied() {
            denialPending = true
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
