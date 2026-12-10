package com.rac.remoteaccess

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.AudioSource
import org.webrtc.audio.JavaAudioDeviceModule

/** Fábrica WebRTC única para o app. */
object Rtc {
    val egl: EglBase by lazy { EglBase.create() }
    private var factory: PeerConnectionFactory? = null

    fun factory(ctx: Context): PeerConnectionFactory {
        factory?.let { return it }
        val app = ctx.applicationContext
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
        val adm = JavaAudioDeviceModule.builder(app)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        return PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    fun iceServers(arr: JSONArray?): List<PeerConnection.IceServer> {
        val out = mutableListOf<PeerConnection.IceServer>()
        if (arr == null) return listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val urls = o.get("urls").let { u -> if (u is JSONArray) List(u.length()) { u.getString(it) } else listOf(u.toString()) }
            val b = PeerConnection.IceServer.builder(urls)
            if (o.has("username")) b.setUsername(o.optString("username"))
            if (o.has("credential")) b.setPassword(o.optString("credential"))
            out += b.createIceServer()
        }
        return out
    }
}

open class SdpAdapter : SdpObserver {
    override fun onCreateSuccess(p0: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(p0: String?) {}
    override fun onSetFailure(p0: String?) {}
}

/**
 * Uma transmissão WebRTC de envio (somente envio) para o painel.
 * kind = "front" | "back" (vídeo 720p até 30 fps, H.264/VP8) ou "mic" (Opus).
 * A criptografia DTLS-SRTP é obrigatória no WebRTC.
 */
class RtcStream(
    private val ctx: Context,
    val kind: String,
    ice: List<PeerConnection.IceServer>,
    private val signal: (JSONObject) -> Unit,
    private val onFailed: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val factory = Rtc.factory(ctx)
    private var capturer: CameraVideoCapturer? = null
    private var helper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    @Volatile private var closed = false
    private val pc: PeerConnection

    init {
        val cfg = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        pc = factory.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                if (!closed) signal(JSONObject().put("type", "candidate").put("candidate", c.sdp)
                    .put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex))
            }
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {
                if (s == PeerConnection.IceConnectionState.FAILED) main.post { if (!closed) onFailed() }
            }
            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: throw IllegalStateException("Falha ao criar conexão WebRTC")

        val sendOnly = RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("rac"))
        if (kind == "mic") {
            audioSource = factory.createAudioSource(MediaConstraints())
            pc.addTransceiver(factory.createAudioTrack("rac-mic", audioSource), sendOnly)
        } else {
            val en = Camera2Enumerator(ctx)
            val name = en.deviceNames.firstOrNull { en.isFrontFacing(it) == (kind == "front") }
                ?: throw IllegalStateException("Câmera ${kindLabel(kind)} não encontrada")
            val cap = en.createCapturer(name, null)
            capturer = cap
            helper = SurfaceTextureHelper.create("rac-capture", Rtc.egl.eglBaseContext)
            videoSource = factory.createVideoSource(false)
            cap.initialize(helper, ctx, videoSource!!.capturerObserver)
            cap.startCapture(1280, 720, 30)
            val tr = pc.addTransceiver(factory.createVideoTrack("rac-cam", videoSource), sendOnly)
            // Prioriza fluidez e limita o bitrate para redes móveis
            tr.sender.parameters.let { p ->
                p.degradationPreference = RtpParameters.DegradationPreference.BALANCED
                p.encodings.forEach { it.maxBitrateBps = 2_500_000 }
                tr.sender.parameters = p
            }
        }
    }

    fun offer() {
        pc.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(p0: SessionDescription) {
                pc.setLocalDescription(SdpAdapter(), p0)
                signal(JSONObject().put("type", "offer").put("sdp", p0.description))
            }
        }, MediaConstraints())
    }

    fun onSignal(d: JSONObject) {
        if (closed) return
        when (d.optString("type")) {
            "answer" -> pc.setRemoteDescription(SdpAdapter(), SessionDescription(SessionDescription.Type.ANSWER, d.getString("sdp")))
            "candidate" -> pc.addIceCandidate(IceCandidate(d.optString("sdpMid"), d.optInt("sdpMLineIndex"), d.getString("candidate")))
        }
    }

    fun stop() {
        if (closed) return
        closed = true
        try { capturer?.stopCapture() } catch (_: Throwable) {}
        pc.dispose()
        videoSource?.dispose()
        audioSource?.dispose()
        capturer?.dispose()
        helper?.dispose()
    }
}
