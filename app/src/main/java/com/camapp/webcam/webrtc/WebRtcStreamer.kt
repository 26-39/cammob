package com.camapp.webcam.webrtc

import android.content.Context
import android.util.Log
import androidx.lifecycle.LifecycleOwner
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer

interface WebRtcStreamerCallbacks {
    fun onLocalSdpOffer(sdp: String)
    fun onLocalIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int)
    fun onCameraSwitchRequested(lens: String)
    fun onConnectionStateChanged(connected: Boolean)
}

class WebRtcStreamer(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val callbacks: WebRtcStreamerCallbacks
) {
    private val eglBase: EglBase = EglBase.create()
    private val factory: PeerConnectionFactory
    private var peerConnection: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var videoSender: RtpSender? = null
    private var capturer: CameraXVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var controlChannel: DataChannel? = null

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )

        // Hardware MediaCodec H.264 encoder factory
        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    fun startStreaming(
        width: Int,
        height: Int,
        fps: Int,
        maxBitrateKbps: Int,
        initialLens: String
    ) {
        stopStreaming()

        // Host-only ICE: empty iceServers -> no STUN/TURN ever used
        val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAX_BUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                if (IcePolicy.isHostCandidate(candidate.sdp)) {
                    callbacks.onLocalIceCandidate(
                        candidate.sdp,
                        candidate.sdpMid,
                        candidate.sdpMLineIndex
                    )
                }
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                callbacks.onConnectionStateChanged(
                    newState == PeerConnection.PeerConnectionState.CONNECTED
                )
            }

            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddStream(p0: MediaStream?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(p0: org.webrtc.RtpReceiver?, p1: Array<out MediaStream>?) {}
        }) ?: throw IllegalStateException("Failed to create PeerConnection")

        peerConnection = pc

        // Setup DataChannel "control"
        val dcInit = DataChannel.Init().apply { ordered = true }
        val dc = pc.createDataChannel("control", dcInit)
        controlChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                handleControlMessage(String(bytes, Charsets.UTF_8))
            }
        })

        // Setup CameraX -> SurfaceTextureHelper -> MediaCodec H.264 VideoTrack
        surfaceTextureHelper = SurfaceTextureHelper.create("CamAppCaptureThread", eglBase.eglBaseContext)
        val camCapturer = CameraXVideoCapturer(context, lifecycleOwner, initialLens)
        capturer = camCapturer

        val source = factory.createVideoSource(false)
        videoSource = source
        camCapturer.initialize(surfaceTextureHelper!!, context.applicationContext, source.capturerObserver)
        camCapturer.startCapture(width, height, fps)

        val track = factory.createVideoTrack("camapp_video", source)
        track.setEnabled(true)
        videoTrack = track

        val transceiver = pc.addTransceiver(
            track,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
        )
        videoSender = transceiver.sender
        applyBitrateCap(maxBitrateKbps)

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                val h264Sdp = IcePolicy.preferH264InSdp(
                    IcePolicy.filterSdpToHostCandidates(desc.description)
                )
                val filteredOffer = SessionDescription(desc.type, h264Sdp)
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        callbacks.onLocalSdpOffer(h264Sdp)
                    }
                    override fun onSetFailure(err: String?) {
                        Log.e(TAG, "setLocalDescription failed: $err")
                    }
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, filteredOffer)
            }
            override fun onCreateFailure(err: String?) {
                Log.e(TAG, "createOffer failed: $err")
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())
    }

    fun setRemoteAnswer(sdp: String) {
        val hostOnly = IcePolicy.filterSdpToHostCandidates(sdp)
        peerConnection?.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {}
            override fun onSetFailure(err: String?) {
                Log.e(TAG, "setRemoteDescription failed: $err")
            }
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
        }, SessionDescription(SessionDescription.Type.ANSWER, hostOnly))
    }

    fun addRemoteIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (!IcePolicy.isHostCandidate(candidate)) return
        peerConnection?.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
    }

    fun switchCamera(lens: String, allowLaptopAccess: Boolean, onDone: (String) -> Unit) {
        capturer?.switchLens(lens) { activeLens ->
            sendCameraState(activeLens, true, allowLaptopAccess)
            onDone(activeLens)
        }
    }

    fun sendCameraState(lens: String, streaming: Boolean, allowLaptopAccess: Boolean) {
        sendControlJson(
            JSONObject().apply {
                put("type", "camera_state")
                put("lens", lens)
                put("streaming", streaming)
                put("allowLaptopAccess", allowLaptopAccess)
            }
        )
    }

    fun applyBitrateCap(maxBitrateKbps: Int) {
        val sender = videoSender ?: return
        val params = sender.parameters ?: return
        for (enc in params.encodings) {
            enc.maxBitrateBps = maxBitrateKbps.coerceIn(500, 12000) * 1000
            enc.minBitrateBps = 400_000
            enc.maxFramerate = 60
        }
        sender.parameters = params
    }

    fun stopStreaming() {
        try {
            capturer?.stopCapture()
            capturer?.dispose()
        } catch (_: Exception) {}
        capturer = null

        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null
        surfaceTextureHelper?.dispose()
        surfaceTextureHelper = null

        controlChannel?.close()
        controlChannel = null
        peerConnection?.close()
        peerConnection = null
        videoSender = null
    }

    fun release() {
        stopStreaming()
        factory.dispose()
        eglBase.release()
    }

    private fun handleControlMessage(raw: String) {
        try {
            val msg = JSONObject(raw)
            when (msg.optString("type")) {
                "switch_camera" -> {
                    callbacks.onCameraSwitchRequested(msg.optString("lens", "toggle"))
                }
                "set_bitrate" -> {
                    val kbps = msg.optInt("maxBitrateKbps", 4000)
                    applyBitrateCap(kbps)
                }
                "ping" -> {
                    sendControlJson(
                        JSONObject().apply {
                            put("type", "pong")
                            put("ts", msg.optDouble("ts", 0.0))
                        }
                    )
                }
            }
        } catch (_: Exception) {}
    }

    private fun sendControlJson(obj: JSONObject) {
        val dc = controlChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    companion object {
        private const val TAG = "CamAppWebRtc"
    }
}
