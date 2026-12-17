package com.camapp.webcam

import com.camapp.webcam.crypto.CryptoManager
import com.camapp.webcam.webrtc.IcePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolSecurityTest {

    @Test
    fun ecdsaP256SignVerifyAndFingerprint() {
        val kp = CryptoManager.generateEcP256KeyPair()
        assertEquals(32, kp.fingerprint.length)

        val message = "AUTH|nonceD|nonceC|phone1|desktop1"
        val sig = CryptoManager.sign(kp.privateKeyPkcs8Base64, message)

        assertTrue(CryptoManager.verify(kp.publicKeySpkiBase64, message, sig))
        assertFalse(CryptoManager.verify(kp.publicKeySpkiBase64, "${message}_tampered", sig))
    }

    @Test
    fun icePolicyStripsNonHostCandidatesAndPrefersH264() {
        val sdp = listOf(
            "v=0",
            "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98",
            "a=rtpmap:96 VP8/90000",
            "a=rtpmap:97 H264/90000",
            "a=rtpmap:98 VP9/90000",
            "a=candidate:1 1 UDP 2122252543 192.168.1.10 50000 typ host",
            "a=candidate:2 1 UDP 1685987071 203.0.113.9 50000 typ srflx raddr 192.168.1.10 rport 50000",
            "a=candidate:3 1 UDP 41885439 198.51.100.4 3478 typ relay raddr 203.0.113.9 rport 50000"
        ).joinToString("\r\n")

        val hostOnly = IcePolicy.filterSdpToHostCandidates(sdp)
        assertTrue(hostOnly.contains("typ host"))
        assertFalse(hostOnly.contains("typ srflx"))
        assertFalse(hostOnly.contains("typ relay"))

        val preferred = IcePolicy.preferH264InSdp(hostOnly)
        assertTrue(preferred.contains("m=video 9 UDP/TLS/RTP/SAVPF 97 96 98"))
    }
}
