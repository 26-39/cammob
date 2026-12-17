package com.camapp.webcam.network

import android.util.Log
import com.camapp.webcam.crypto.CryptoManager
import com.camapp.webcam.data.PairedDesktop
import com.camapp.webcam.data.TrustRepository
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

data class QrPairingData(
    val desktopId: String,
    val desktopName: String,
    val pubKey: String,
    val fingerprint: String,
    val port: Int,
    val ips: List<String>,
    val token: String
) {
    companion object {
        fun parse(rawJson: String): QrPairingData? {
            return try {
                val obj = JSONObject(rawJson)
                if (obj.optInt("v", 0) != 1) return null
                val ipsArr = obj.optJSONArray("ips")
                val ips = mutableListOf<String>()
                if (ipsArr != null) {
                    for (i in 0 until ipsArr.length()) ips.add(ipsArr.getString(i))
                }
                QrPairingData(
                    desktopId = obj.getString("desktopId"),
                    desktopName = obj.getString("desktopName"),
                    pubKey = obj.getString("pubKey"),
                    fingerprint = obj.getString("fingerprint"),
                    port = obj.getInt("port"),
                    ips = ips,
                    token = obj.getString("token")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

interface SignalingListener {
    fun onConnectedAndAuthenticated(desktopId: String, desktopName: String)
    fun onPaired(desktop: PairedDesktop)
    fun onStreamRequested(requestId: String, width: Int, height: Int, fps: Int, maxBitrateKbps: Int)
    fun onSdpAnswer(sdp: String)
    fun onRemoteIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int)
    fun onStreamStopped()
    fun onDisconnected(reason: String)
}

class LocalSignalingClient(
    private val trustRepo: TrustRepository,
    private val listener: SignalingListener
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var pendingPairing: QrPairingData? = null
    private var activeDesktop: PairedDesktop? = null
    private var nonceC: String = ""
    private var targetIp: String = ""
    private var targetPort: Int = 0
    private var allowStateProvider: () -> Boolean = { trustRepo.isAllowLaptopAccess() }
    private var lensProvider: () -> String = { "rear" }

    fun setStateProviders(allowProvider: () -> Boolean, lensProvider: () -> String) {
        this.allowStateProvider = allowProvider
        this.lensProvider = lensProvider
    }

    fun pairWithQr(qr: QrPairingData) {
        val ip = qr.ips.firstOrNull() ?: return
        pendingPairing = qr
        activeDesktop = null
        connectSocket(ip, qr.port, qr.token)
    }

    fun connectToPaired(desktop: PairedDesktop, ip: String, port: Int) {
        pendingPairing = null
        activeDesktop = desktop
        connectSocket(ip, port, null)
    }

    fun isConnected(): Boolean = webSocket != null

    fun send(payload: JSONObject) {
        webSocket?.send(payload.toString())
    }

    fun disconnect() {
        webSocket?.close(1000, "Client closing")
        webSocket = null
    }

    private fun randomHex(bytes: Int = 16): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    private fun connectSocket(ip: String, port: Int, pairingToken: String?) {
        disconnect()
        targetIp = ip
        targetPort = port
        nonceC = randomHex(16)

        val url = "ws://$ip:$port"
        val request = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val hello = JSONObject().apply {
                    put("type", "hello")
                    put("phoneId", trustRepo.getPhoneId())
                    put("phoneName", trustRepo.getPhoneName())
                    put("nonceC", nonceC)
                    if (pairingToken != null) put("token", pairingToken)
                }
                ws.send(hello.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleJsonMessage(ws, JSONObject(text))
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Signaling socket failure: ${t.message}")
                if (webSocket == ws) webSocket = null
                listener.onDisconnected(t.message ?: "Connection failed")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (webSocket == ws) webSocket = null
                listener.onDisconnected(reason.ifEmpty { "Disconnected" })
            }
        })
    }

    private fun handleJsonMessage(ws: WebSocket, msg: JSONObject) {
        val phoneKeys = trustRepo.getOrCreateKeyPair()
        val phoneId = trustRepo.getPhoneId()

        when (msg.optString("type")) {
            "challenge" -> {
                val desktopId = msg.getString("desktopId")
                val nonceD = msg.getString("nonceD")
                val desktopSig = msg.getString("desktopSignature")

                val qr = pendingPairing
                if (qr != null) {
                    val verifyPayload = "PAIR_CHALLENGE|$nonceC|$nonceD|${qr.token}"
                    if (!CryptoManager.verify(qr.pubKey, verifyPayload, desktopSig)) {
                        ws.close(4002, "Desktop signature verification failed")
                        return
                    }
                    val pairMsg = "PAIR|${qr.token}|$nonceD|$desktopId|$phoneId"
                    val phoneSig = CryptoManager.sign(phoneKeys.privateKeyPkcs8Base64, pairMsg)
                    ws.send(
                        JSONObject().apply {
                            put("type", "pair_request")
                            put("phoneId", phoneId)
                            put("phoneName", trustRepo.getPhoneName())
                            put("phonePubKey", phoneKeys.publicKeySpkiBase64)
                            put("token", qr.token)
                            put("phoneSignature", phoneSig)
                        }.toString()
                    )
                } else {
                    val desktop = activeDesktop ?: trustRepo.findDesktop(desktopId)
                    if (desktop == null) {
                        ws.close(4001, "Unknown desktop")
                        return
                    }
                    val verifyPayload = "AUTH_CHALLENGE|$nonceC|$nonceD|$desktopId|$phoneId"
                    if (!CryptoManager.verify(desktop.pubKey, verifyPayload, desktopSig)) {
                        ws.close(4002, "Desktop mutual auth failed")
                        return
                    }
                    val authMsg = "AUTH|$nonceD|$nonceC|$phoneId|$desktopId"
                    val phoneSig = CryptoManager.sign(phoneKeys.privateKeyPkcs8Base64, authMsg)
                    ws.send(
                        JSONObject().apply {
                            put("type", "auth_response")
                            put("phoneId", phoneId)
                            put("phoneSignature", phoneSig)
                            put("allowLaptopAccess", allowStateProvider())
                            put("lens", lensProvider())
                        }.toString()
                    )
                }
            }

            "pair_ack" -> {
                val qr = pendingPairing ?: return
                val paired = PairedDesktop(
                    desktopId = qr.desktopId,
                    desktopName = qr.desktopName,
                    pubKey = qr.pubKey,
                    fingerprint = qr.fingerprint,
                    lastIp = targetIp,
                    lastPort = targetPort,
                    pairedAt = System.currentTimeMillis()
                )
                trustRepo.savePairedDesktop(paired)
                activeDesktop = paired
                pendingPairing = null
                listener.onPaired(paired)
                listener.onConnectedAndAuthenticated(paired.desktopId, paired.desktopName)
            }

            "auth_result" -> {
                if (msg.optBoolean("ok", false)) {
                    val d = activeDesktop
                    if (d != null) {
                        trustRepo.updateDesktopEndpoint(d.desktopId, targetIp, targetPort)
                        listener.onConnectedAndAuthenticated(d.desktopId, d.desktopName)
                    }
                } else {
                    ws.close(4003, msg.optString("reason", "Auth rejected"))
                }
            }

            "stream_request" -> {
                listener.onStreamRequested(
                    requestId = msg.optString("requestId", ""),
                    width = msg.optInt("preferredWidth", 1280),
                    height = msg.optInt("preferredHeight", 720),
                    fps = msg.optInt("preferredFps", 30),
                    maxBitrateKbps = msg.optInt("maxBitrateKbps", 4000)
                )
            }

            "sdp_answer" -> {
                listener.onSdpAnswer(msg.getString("sdp"))
            }

            "ice_candidate" -> {
                listener.onRemoteIceCandidate(
                    candidate = msg.getString("candidate"),
                    sdpMid = msg.optString("sdpMid", null),
                    sdpMLineIndex = msg.optInt("sdpMLineIndex", 0)
                )
            }

            "stream_stop" -> {
                listener.onStreamStopped()
            }
        }
    }

    companion object {
        private const val TAG = "CamAppSignaling"
    }
}
