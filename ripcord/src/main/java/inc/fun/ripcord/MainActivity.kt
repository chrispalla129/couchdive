package inc.`fun`.ripcord

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.FrameLayout
import inc.`fun`.joyride.PhoneTv
import inc.`fun`.ripcord.TalkService.Phase

/** Connects to a TV with the QR code on its screen, then talks to it. The TV has the ChatGPT account, so this needs none. */
class MainActivity : Activity() {
    private lateinit var view: PageView
    /** From the TV's web page, waiting for the person to agree. */
    private var offer: PhoneTv? = null
    private var pairing = false
    private var problem = ""
    private var denied = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        view = PageView(this)
        setContentView(FrameLayout(this).apply {
            keepClearOfSystemBars()
            addView(view)
        })
        if (state == null || state.getBoolean("offered")) open(intent)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean("offered", offer != null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        open(intent)
    }

    override fun onResume() {
        super.onResume()
        TalkService.changed = ::refresh
        refresh()
    }

    override fun onPause() {
        TalkService.changed = {}
        super.onPause()
    }

    private fun open(intent: Intent) {
        val link = intent.data ?: return
        offer = PhoneTv.from(link)
        problem = if (offer == null) getString(R.string.bad_code) else ""
    }

    private fun refresh() {
        val state = TalkService.state
        val offered = offer
        val tv = PhoneTv.saved(this)
        fun words(id: Int) = problem.ifEmpty { state.message.ifEmpty { getString(id) } }
        when {
            pairing -> view.show(getString(R.string.pairing), "", 0f, getString(R.string.pairing), {})
            offered != null -> view.show(getString(R.string.pair_title, offered.name), problem.ifEmpty { getString(R.string.pair_help) }, 0f,
                getString(R.string.pair), { withNetwork { pair(offered) } },
                getString(android.R.string.cancel), { offer = null; problem = ""; refresh() })
            tv == null -> view.show(getString(R.string.none_title), problem.ifEmpty { getString(R.string.none_help) }, 0f,
                getString(R.string.scan), ::scan)
            state.phase != Phase.IDLE -> view.show(
                getString(if (state.phase == Phase.LISTENING) R.string.listening else R.string.connecting, tv.name),
                getString(R.string.listening_help), state.level, getString(R.string.stop),
                { startService(Intent(this, TalkService::class.java).setAction("stop")) })
            else -> view.show(getString(R.string.talk, tv.name), words(R.string.talk_help), 0f,
                getString(if (denied) R.string.open_app_info else R.string.start), { if (denied) openAppInfo() else withNetwork(::start) },
                getString(R.string.forget), {
                    PhoneTv.forget(this)
                    problem = ""
                    TalkService.update { TalkService.State() }
                })
        }
    }

    private fun scan() {
        problem = ""
        startActivityForResult(Intent(this, ScanActivity::class.java), 0)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        val tv = data?.getStringExtra(ScanActivity.CODE)?.let(PhoneTv::scanned)
        if (tv != null) withNetwork { pair(tv) } // Scanning it was the agreement.
        else if (result == ScanActivity.NO_CAMERA) problem = getString(R.string.no_camera)
    }

    private fun pair(tv: PhoneTv) {
        if (pairing) return
        pairing = true
        problem = ""
        refresh()
        Thread {
            val failure = runCatching { tv.connect().close() }.exceptionOrNull()
            runOnUiThread {
                pairing = false
                if (failure == null) {
                    tv.save(this)
                    offer = null
                    // What went wrong before no longer matters.
                    TalkService.update { if (it.phase == Phase.IDLE) TalkService.State() else it }
                } else {
                    Log.w("Ripcord", "Pairing failed: ${failure.javaClass.simpleName}")
                    problem = getString(R.string.pair_failed)
                }
                refresh()
            }
        }.start()
    }

    private fun start() {
        problem = ""
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        startForegroundService(Intent(this, TalkService::class.java))
    }

    private var next: () -> Unit = {}
    /** Android 17 asks before an app may reach other devices at home. */
    private fun withNetwork(then: () -> Unit) {
        if (Build.VERSION.SDK_INT < 37 || checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED)
            return then()
        next = then
        requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), NETWORK)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (grants.isEmpty()) return
        val granted = grants[0] == PackageManager.PERMISSION_GRANTED
        if (granted && code == NETWORK) next()
        else if (granted) start()
        else {
            problem = getString(if (code == NETWORK) R.string.allow_network else R.string.allow_microphone)
            denied = !shouldShowRequestPermissionRationale(names[0])
            refresh()
        }
    }

    private fun openAppInfo() {
        denied = false
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private companion object { const val MICROPHONE = 1; const val NETWORK = 2 }
}
