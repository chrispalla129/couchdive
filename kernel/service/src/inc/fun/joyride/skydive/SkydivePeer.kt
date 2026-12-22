package inc.`fun`.joyride.skydive

import android.content.*
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.*
import android.util.Log
import inc.`fun`.joyride.ChatLogin
import kotlinx.coroutines.*
import org.webrtc.audio.JavaAudioDeviceModule
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.PeerConnection.*
import org.webrtc.RtpTransceiver.RtpTransceiverDirection.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors

internal open class PeerEvents : Observer {
    val gathered = CompletableDeferred<Unit>()
    override fun onIceGatheringChange(state: IceGatheringState) {
        if (state == IceGatheringState.COMPLETE) gathered.complete(Unit)
    }
    override fun onIceConnectionChange(state: IceConnectionState) {}
    override fun onIceConnectionReceivingChange(value: Boolean) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
    override fun onSignalingChange(state: SignalingState) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(channel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
}

internal class Description : SdpObserver {
    private val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(value: SessionDescription) { result.complete(value) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(message: String) { result.completeExceptionally(IllegalStateException()) }
    override fun onSetFailure(message: String) = onCreateFailure(message)
    suspend fun await() = withTimeout(10_000) { result.await() }
}

internal class SkydivePeer(private val owner: SkydiveForeground, private val task: String,
    private val permission: Intent?, private var size: Pair<Int, Int>) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Skydive-WebRTC") }.asCoroutineDispatcher()
    private val scope = CoroutineScope(worker + SupervisorJob())
    private val login = ChatLogin(owner)
    private val voice = task.isEmpty()
    private val ink = true
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var video: VideoSource? = null
    private var fps = SkydiveVideo.MAX_FPS
    private var track: VideoTrack? = null
    private var audio: AudioSource? = null
    private var mic: AudioTrack? = null
    private var texture: SurfaceTextureHelper? = null
    @Volatile private var capture: VideoCapturer? = null
    // TVs drop video frames while the screen is mirrored, so they send screenshots instead.
    private val screenshots = owner.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    @Volatile private var channel: DataChannel? = null
    @Volatile private var exchange: SkydiveSignaling? = null
    @Volatile private var closed = false
    @Volatile private var live = false
    private val calls = SkydiveCalls(owner, ::send, ::activate, { outcome ->
        when (outcome) {
            SkydiveCalls.Outcome.FINISHED -> finish(null)
            SkydiveCalls.Outcome.FAILED -> finish("Session declined or interrupted")
            SkydiveCalls.Outcome.ACCESS_DENIED -> finish("Skydive access denied", denied = true)
            SkydiveCalls.Outcome.LIMITED -> finish(USAGE_LIMIT_MESSAGE)
        }
    }, owner::dispatch)
    private fun finish(reason: String?, denied: Boolean = false) {
        main.post { if (!closed) owner.end(reason, accessDenied = denied) }
    }
    private fun send(text: String) {
        if (closed) return
        scope.launch {
            if (!closed && channel?.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false)) != true)
                finish("Connection lost")
        }
    }

    fun interrupt() = calls.post("interrupt")

    @Volatile private var phone: PhoneAudio? = null
    @Volatile private var microphone: JavaAudioDeviceModule? = null
    /** Takes sound from a phone and leaves the TV's own microphone closed. */
    fun usePhone(audio: PhoneAudio) {
        phone = audio
        microphone?.setAudioRecordEnabled(false)
    }

    /** Takes a TV picture soon; few are taken while a video plays. See [SkydiveScreenshots.refresh]. */
    fun refresh(afterMs: Long = SkydiveScreenshots.SETTLED_MS, again: Boolean = false) {
        (capture as? SkydiveScreenshots)?.refresh(afterMs, again)
    }

    fun setRecording(enabled: Boolean, applied: () -> Unit) {
        scope.launch {
            if (closed || !voice || (enabled && owner.muted != false)) return@launch
            try {
                if (enabled) pc!!.setAudioRecording(true)
                check(mic!!.setEnabled(enabled))
                if (!enabled) pc!!.setAudioRecording(false)
                main.post { if (!closed) applied() }
            } catch (_: Exception) { finish("Could not update microphone") }
        }
    }

    private val events = object : PeerEvents() {
        override fun onConnectionChange(state: PeerConnectionState) {
            if (state == PeerConnectionState.FAILED || state == PeerConnectionState.DISCONNECTED ||
                state == PeerConnectionState.CLOSED) finish("Connection lost")
        }
    }
    private val listener = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            scope.launch { if (!closed && channel?.state() == DataChannel.State.CLOSED) finish("Channel closed") }
        }
        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary || buffer.data.remaining() > 65536) return finish("Invalid message")
            val data = Charsets.UTF_8.decode(buffer.data).toString()
            logEvent(eventKinds(data))
            calls.post("event", data)
        }
    }

    private var lastEvent = ""
    private var lastEventAt = 0L
    // Without this a request the AI ignored looks the same as one it never heard. Repeats are streamed updates.
    private fun logEvent(kinds: String) {
        if (kinds.startsWith("telemetry.") || kinds.startsWith("input.accepted")) return
        val now = SystemClock.uptimeMillis()
        if (kinds != lastEvent || now - lastEventAt > 2_000) Log.i("Couchdive", "AI sent $kinds")
        lastEvent = kinds
        lastEventAt = now
    }

    private val link = SkydiveLink({ Log.i("Couchdive", it) }) { weak -> main.post { if (!closed) owner.connectionWeak(weak) } }
    private fun watchConnection() = scope.launch {
        while (!closed) {
            pc?.getStats { if (!closed) link.update(it.statsMap.values) }
            delay(1_000)
        }
    }

    fun start() {
        scope.launch {
            var stage = "WebRTC"
            try {
                initialize(owner)
                val context = EglBase.create().also { egl = it }.eglBaseContext
                val encoder = SkydiveVideo(context, { owner.generation }, { epoch, stamp, w, h ->
                    if (live && !closed) main.post {
                        if (!closed && owner.frame(epoch, stamp, w, h)) calls.post("frame", JSONObject()
                            .put("input_window", epoch).put("frame_id", stamp).put("input_video_capture_ntp_ms", stamp)
                            .put("width", w).put("height", h))
                    }
                }, { finish("Video encoding failed") }, software = screenshots)
                stage = "H.264"
                check(encoder.supportedCodecs.isNotEmpty())
                fps = if (screenshots) 3 else encoder.maxFps
                val builder = PeerConnectionFactory.builder().setVideoEncoderFactory(encoder)
                    .setVideoDecoderFactory(HardwareVideoDecoderFactory(context))
                val device = if (voice) JavaAudioDeviceModule.builder(owner.applicationContext)
                    .setAudioBufferCallback { buffer, _, channels, _, _, at -> phone?.fill(buffer, channels); at }
                    .createAudioDeviceModule() else null
                microphone = device
                owner.phoneAudio?.let(::usePhone)
                val f = try {
                    if (device != null) builder.setAudioDeviceModule(device)
                    builder.createPeerConnectionFactory()
                } finally {
                    device?.release()
                }
                factory = f
                val peer = checkNotNull(f.createPeerConnection(RTCConfiguration(emptyList()).apply {
                    sdpSemantics = SdpSemantics.UNIFIED_PLAN
                    bundlePolicy = BundlePolicy.MAXBUNDLE
                    tcpCandidatePolicy = TcpCandidatePolicy.DISABLED
                    // Lets Wi-Fi and routers send voice before pictures.
                    enableDscp = true
                }, events))
                pc = peer
                peer.setAudioPlayout(false)
                peer.setAudioRecording(false)
                if (voice) {
                    // Nothing is played back, so echo cancellation has no reference and only costs a TV's CPU.
                    val constraints = MediaConstraints().apply {
                        if (screenshots) mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
                    }
                    val source = f.createAudioSource(constraints).also { audio = it }
                    mic = f.createAudioTrack("mic", source).apply { check(setEnabled(false)) }
                    SkydiveVideo.prioritize(peer.addTransceiver(mic, RtpTransceiver.RtpTransceiverInit(SEND_RECV)).sender)
                } else peer.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                    RtpTransceiver.RtpTransceiverInit(SEND_ONLY))
                val source = f.createVideoSource(true).also { video = it }
                source.adaptOutputFormat(size.first, size.second, fps)
                track = f.createVideoTrack("screen", source)
                val sender = peer.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(SEND_ONLY)).sender
                SkydiveVideo.configure(sender, if (screenshots) 2_000_000 else 1_500_000)
                channel = peer.createDataChannel("", DataChannel.Init().apply { negotiated = true; id = 0 })
                channel!!.registerObserver(listener)
                stage = "Offer"
                val offer = Description().also { peer.createOffer(it, MediaConstraints()) }.await()!!
                Description().also { peer.setLocalDescription(it, offer) }.await()
                withTimeout(5000) { events.gathered.await() }
                val sdp = peer.localDescription.description
                check(sdp.contains("H264/"))
                if (closed) return@launch
                stage = "Sign-in or signaling"
                val answer = withContext(Dispatchers.IO) {
                    var refresh = false
                    val signal = SkydiveSignaling({ login.access(refresh) }, SystemClock::elapsedRealtime,
                        owner.handshake, Dispatchers.IO.asExecutor()).also { exchange = it }
                    if (closed) error("Stopped")
                    try { signal.answer(sdp, ink, screenshots) }
                    catch (e: SkydiveSignaling.Status) {
                        if (e.code != 401 || closed) throw e
                        refresh = true
                        signal.answer(sdp, ink, screenshots)
                    }
                }
                if (closed) return@launch
                stage = "Answer"
                calls.post("start", JSONObject().put("id", answer.id()).put("task", task).put("ink", ink)
                    .put("tv", screenshots)
                    .put("apps", org.json.JSONArray(owner.appNames()))
                    .put("searchable", org.json.JSONArray(owner.searchableNames())))
                Description().also { peer.setRemoteDescription(it,
                    SessionDescription(SessionDescription.Type.ANSWER, answer.sdp())) }.await()
            } catch (e: SkydiveSignaling.Status) {
                if (e.usageLimited()) finish(USAGE_LIMIT_MESSAGE)
                else finish("Skydive HTTP ${e.code} ${e.category}".trimEnd(), e.accessDenied())
            } catch (e: Exception) {
                Log.w("Couchdive", "$stage failed: " + e.javaClass.simpleName)
                finish("$stage failed")
            }
        }
    }

    // Serialize with activation and shutdown. Resize the existing projection
    // rather than consuming the single-use screen sharing grant again.
    fun resize(next: Pair<Int, Int>) {
        scope.launch {
            if (closed || next == size) return@launch
            size = next
            try {
                video?.adaptOutputFormat(next.first, next.second, fps)
                capture?.changeCaptureFormat(next.first, next.second, fps)
            } catch (_: Exception) { finish("Screen resize failed") }
        }
    }

    private fun activate() {
        if (closed) return
        scope.launch {
            try {
                if (closed) return@launch
                val capturer = if (screenshots) SkydiveScreenshots(SkydiveWindows.instance!!)
                else ScreenCapturerAndroid(permission!!, object : MediaProjection.Callback() {
                    override fun onStop() = finish(null)
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post { if (!closed) owner.observe() }
                    }
                })
                val helper = SurfaceTextureHelper.create("Skydive-screen", egl!!.eglBaseContext)
                texture = helper
                val sink = video!!.capturerObserver
                capturer.initialize(helper, owner, object : CapturerObserver by sink {
                    override fun onFrameCaptured(frame: VideoFrame) {
                        if (live && !closed && owner.generation >= 0) sink.onFrameCaptured(frame)
                    }
                })
                capture = capturer
                live = true
                capturer.startCapture(size.first, size.second, fps)
                main.post { if (!closed) owner.connected(voice) }
                if (voice) watchConnection()
            } catch (_: Exception) { finish("Screen capture failed") }
        }
    }

    override fun close() {
        closed = true
        live = false
        exchange?.close()
        calls.close()
        scope.launch {
            mic?.setEnabled(false)
            pc?.setAudioRecording(false)
            runCatching { capture?.stopCapture() }
            capture?.dispose()
            channel?.unregisterObserver()
            channel?.dispose()
            channel = null
            pc?.dispose()
            track?.dispose()
            mic?.dispose()
            audio?.dispose()
            video?.dispose()
            texture?.dispose()
            factory?.dispose()
            egl?.release()
            worker.close()
        }
    }

    companion object {
        private const val USAGE_LIMIT_MESSAGE = "Skydive usage limit reached"
        private var initialized = false
        @Synchronized private fun initialize(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).createInitializationOptions())
            initialized = true
        }
    }
}
