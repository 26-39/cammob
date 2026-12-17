package com.camapp.webcam.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import com.camapp.webcam.R
import com.camapp.webcam.data.PairedDesktop
import com.camapp.webcam.data.TrustRepository
import com.camapp.webcam.network.DiscoveredDesktop
import com.camapp.webcam.network.LocalSignalingClient
import com.camapp.webcam.network.NsdDiscoveryManager
import com.camapp.webcam.network.QrPairingData
import com.camapp.webcam.network.SignalingListener
import com.camapp.webcam.ui.MainActivity
import com.camapp.webcam.webrtc.WebRtcStreamer
import com.camapp.webcam.webrtc.WebRtcStreamerCallbacks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

data class PendingStreamPrompt(
    val requestId: String,
    val desktopName: String,
    val fingerprint: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val maxBitrateKbps: Int
)

data class ServiceUiState(
    val connectedDesktopName: String? = null,
    val connectedDesktopId: String? = null,
    val streaming: Boolean = false,
    val lens: String = "rear",
    val allowLaptopAccess: Boolean = false,
    val statusText: String = "Standby · Searching local network",
    val pendingPrompt: PendingStreamPrompt? = null,
    val pairedDesktops: List<PairedDesktop> = emptyList()
)

class CameraStreamService : LifecycleService(), SignalingListener, WebRtcStreamerCallbacks {

    inner class LocalBinder : Binder() {
        fun getService(): CameraStreamService = this@CameraStreamService
    }

    private val binder = LocalBinder()
    private lateinit var trustRepo: TrustRepository
    private lateinit var signaling: LocalSignalingClient
    private lateinit var nsd: NsdDiscoveryManager
    private var streamer: WebRtcStreamer? = null

    private val _uiState = MutableStateFlow(ServiceUiState())
    val uiState: StateFlow<ServiceUiState> = _uiState

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()

        trustRepo = TrustRepository(this)
        signaling = LocalSignalingClient(trustRepo, this)
        signaling.setStateProviders(
            allowProvider = { trustRepo.isAllowLaptopAccess() },
            lensProvider = { _uiState.value.lens }
        )

        streamer = WebRtcStreamer(this, this, this)

        _uiState.value = _uiState.value.copy(
            allowLaptopAccess = trustRepo.isAllowLaptopAccess(),
            pairedDesktops = trustRepo.getPairedDesktops()
        )

        nsd = NsdDiscoveryManager(this) { discovered ->
            handleDiscoveredDesktop(discovered)
        }
        nsd.start()

        startForegroundCameraService("Standby · Local network only")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_STREAM -> stopStreaming()
            ACTION_SWITCH_CAMERA -> switchCamera("toggle")
            ACTION_ALLOW_PROMPT -> resolveAccessPrompt(true)
            ACTION_DENY_PROMPT -> resolveAccessPrompt(false)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onDestroy() {
        nsd.stop()
        signaling.disconnect()
        streamer?.release()
        streamer = null
        super.onDestroy()
    }

    fun pairWithQr(rawJson: String): Boolean {
        val qr = QrPairingData.parse(rawJson) ?: return false
        _uiState.value = _uiState.value.copy(statusText = "Pairing with ${qr.desktopName}...")
        signaling.pairWithQr(qr)
        return true
    }

    fun setAllowLaptopAccess(allowed: Boolean) {
        trustRepo.setAllowLaptopAccess(allowed)
        _uiState.value = _uiState.value.copy(allowLaptopAccess = allowed)
        signaling.send(
            JSONObject().apply {
                put("type", "phone_status")
                put("allowLaptopAccess", allowed)
            }
        )
    }

    fun switchCamera(lens: String = "toggle") {
        val current = _uiState.value.lens
        val next = when (lens) {
            "front" -> "front"
            "rear" -> "rear"
            else -> if (current == "rear") "front" else "rear"
        }
        _uiState.value = _uiState.value.copy(lens = next)
        streamer?.switchCamera(next, _uiState.value.allowLaptopAccess) { active ->
            _uiState.value = _uiState.value.copy(lens = active)
            signaling.send(
                JSONObject().apply {
                    put("type", "phone_status")
                    put("lens", active)
                }
            )
            updateForegroundNotification()
        }
    }

    fun stopStreaming() {
        streamer?.stopStreaming()
        signaling.send(JSONObject().apply { put("type", "stream_stop") })
        _uiState.value = _uiState.value.copy(
            streaming = false,
            pendingPrompt = null,
            statusText = if (_uiState.value.connectedDesktopName != null) {
                "Connected to ${_uiState.value.connectedDesktopName} (Standby)"
            } else {
                "Standby · Searching local network"
            }
        )
        updateForegroundNotification()
    }

    fun resolveAccessPrompt(allowed: Boolean) {
        val prompt = _uiState.value.pendingPrompt ?: return
        _uiState.value = _uiState.value.copy(pendingPrompt = null)
        dismissPromptNotification()

        if (!allowed) {
            signaling.send(
                JSONObject().apply {
                    put("type", "stream_decision")
                    put("requestId", prompt.requestId)
                    put("allowed", false)
                    put("reason", "user_denied")
                }
            )
            _uiState.value = _uiState.value.copy(statusText = "Denied stream request from ${prompt.desktopName}")
            return
        }

        beginApprovedStream(prompt.requestId, prompt.width, prompt.height, prompt.fps, prompt.maxBitrateKbps)
    }

    fun unpairDesktop(desktopId: String) {
        trustRepo.removePairedDesktop(desktopId)
        if (_uiState.value.connectedDesktopId == desktopId) {
            stopStreaming()
            signaling.disconnect()
        }
        _uiState.value = _uiState.value.copy(pairedDesktops = trustRepo.getPairedDesktops())
    }

    private fun handleDiscoveredDesktop(discovered: DiscoveredDesktop) {
        val paired = trustRepo.findDesktop(discovered.desktopId) ?: return
        if (signaling.isConnected()) return
        signaling.connectToPaired(paired, discovered.hostIp, discovered.port)
    }

    // --- SignalingListener ---

    override fun onConnectedAndAuthenticated(desktopId: String, desktopName: String) {
        _uiState.value = _uiState.value.copy(
            connectedDesktopId = desktopId,
            connectedDesktopName = desktopName,
            statusText = "Connected to $desktopName · Mutual auth verified"
        )
        updateForegroundNotification()
    }

    override fun onPaired(desktop: PairedDesktop) {
        _uiState.value = _uiState.value.copy(
            pairedDesktops = trustRepo.getPairedDesktops(),
            statusText = "Paired with ${desktop.desktopName}"
        )
    }

    override fun onStreamRequested(
        requestId: String,
        width: Int,
        height: Int,
        fps: Int,
        maxBitrateKbps: Int
    ) {
        // Phone always has final authority over its own camera access
        if (trustRepo.isAllowLaptopAccess()) {
            beginApprovedStream(requestId, width, height, fps, maxBitrateKbps)
        } else {
            val desktopName = _uiState.value.connectedDesktopName ?: "Paired Desktop"
            val fp = trustRepo.findDesktop(_uiState.value.connectedDesktopId ?: "")?.fingerprint ?: ""
            val prompt = PendingStreamPrompt(requestId, desktopName, fp, width, height, fps, maxBitrateKbps)
            _uiState.value = _uiState.value.copy(
                pendingPrompt = prompt,
                statusText = "Approval required for $desktopName"
            )
            postAccessPromptNotification(desktopName, fp)
        }
    }

    private fun beginApprovedStream(
        requestId: String,
        width: Int,
        height: Int,
        fps: Int,
        maxBitrateKbps: Int
    ) {
        signaling.send(
            JSONObject().apply {
                put("type", "stream_decision")
                put("requestId", requestId)
                put("allowed", true)
            }
        )
        _uiState.value = _uiState.value.copy(
            streaming = true,
            statusText = "Streaming H.264 to ${_uiState.value.connectedDesktopName ?: "Desktop"}"
        )
        updateForegroundNotification()
        streamer?.startStreaming(width, height, fps, maxBitrateKbps, _uiState.value.lens)
    }

    override fun onSdpAnswer(sdp: String) {
        streamer?.setRemoteAnswer(sdp)
    }

    override fun onRemoteIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        streamer?.addRemoteIceCandidate(candidate, sdpMid, sdpMLineIndex)
    }

    override fun onStreamStopped() {
        stopStreaming()
    }

    override fun onDisconnected(reason: String) {
        streamer?.stopStreaming()
        _uiState.value = _uiState.value.copy(
            connectedDesktopId = null,
            connectedDesktopName = null,
            streaming = false,
            pendingPrompt = null,
            statusText = "Disconnected ($reason) · Searching local network"
        )
        updateForegroundNotification()
    }

    // --- WebRtcStreamerCallbacks ---

    override fun onLocalSdpOffer(sdp: String) {
        signaling.send(
            JSONObject().apply {
                put("type", "sdp_offer")
                put("sdp", sdp)
            }
        )
    }

    override fun onLocalIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        signaling.send(
            JSONObject().apply {
                put("type", "ice_candidate")
                put("candidate", candidate)
                put("sdpMid", sdpMid)
                put("sdpMLineIndex", sdpMLineIndex)
            }
        )
    }

    override fun onCameraSwitchRequested(lens: String) {
        switchCamera(lens)
    }

    override fun onConnectionStateChanged(connected: Boolean) {
        if (!connected && _uiState.value.streaming) {
            updateForegroundNotification()
        }
    }

    // --- Notifications (Never Suppressed) ---

    private fun startForegroundCameraService(contentText: String) {
        val notification = buildStreamNotification(contentText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateForegroundNotification() {
        val state = _uiState.value
        val msg = when {
            state.streaming -> "Streaming ${state.lens} camera to ${state.connectedDesktopName ?: "Desktop"}"
            state.connectedDesktopName != null -> "Standby · Connected to ${state.connectedDesktopName}"
            else -> "Standby · Waiting for paired desktop on LAN"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildStreamNotification(msg))
    }

    private fun buildStreamNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val switchIntent = PendingIntent.getService(
            this, 1,
            Intent(this, CameraStreamService::class.java).setAction(ACTION_SWITCH_CAMERA),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, CameraStreamService::class.java).setAction(ACTION_STOP_STREAM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_STREAM)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("CamApp Camera Active")
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Switch Lens", switchIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun postAccessPromptNotification(desktopName: String, fingerprint: String) {
        val allowIntent = PendingIntent.getService(
            this, 10,
            Intent(this, CameraStreamService::class.java).setAction(ACTION_ALLOW_PROMPT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val denyIntent = PendingIntent.getService(
            this, 11,
            Intent(this, CameraStreamService::class.java).setAction(ACTION_DENY_PROMPT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 12, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_PROMPT)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Camera access requested")
            .setContentText("$desktopName (${fingerprint.take(10)}) wants to start streaming")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openIntent)
            .addAction(0, "Allow", allowIntent)
            .addAction(0, "Deny", denyIntent)
            .setAutoCancel(true)
            .build()

        getSystemService(NotificationManager::class.java).notify(PROMPT_NOTIFICATION_ID, notification)
    }

    private fun dismissPromptNotification() {
        getSystemService(NotificationManager::class.java).cancel(PROMPT_NOTIFICATION_ID)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_STREAM,
                getString(R.string.notification_channel_stream),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROMPT,
                getString(R.string.notification_channel_prompt),
                NotificationManager.IMPORTANCE_HIGH
            )
        )
    }

    companion object {
        private const val CHANNEL_STREAM = "camapp_stream"
        private const val CHANNEL_PROMPT = "camapp_prompt"
        private const val NOTIFICATION_ID = 1001
        private const val PROMPT_NOTIFICATION_ID = 1002

        const val ACTION_STOP_STREAM = "com.camapp.webcam.STOP_STREAM"
        const val ACTION_SWITCH_CAMERA = "com.camapp.webcam.SWITCH_CAMERA"
        const val ACTION_ALLOW_PROMPT = "com.camapp.webcam.ALLOW_PROMPT"
        const val ACTION_DENY_PROMPT = "com.camapp.webcam.DENY_PROMPT"
    }
}
