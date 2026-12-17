package com.camapp.webcam.crypto

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

data class EcKeyPairEncoded(
    val publicKeySpkiBase64: String,
    val privateKeyPkcs8Base64: String,
    val fingerprint: String
)

object CryptoManager {
    private val b64Encoder = Base64.getEncoder()
    private val b64Decoder = Base64.getDecoder()

    fun generateEcP256KeyPair(): EcKeyPairEncoded {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp: KeyPair = kpg.generateKeyPair()
        val pubB64 = b64Encoder.encodeToString(kp.public.encoded)
        val privB64 = b64Encoder.encodeToString(kp.private.encoded)
        return EcKeyPairEncoded(
            publicKeySpkiBase64 = pubB64,
            privateKeyPkcs8Base64 = privB64,
            fingerprint = computeFingerprint(pubB64)
        )
    }

    fun computeFingerprint(spkiBase64: String): String {
        val der = b64Decoder.decode(spkiBase64)
        val digest = MessageDigest.getInstance("SHA-256").digest(der)
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    fun sign(privateKeyPkcs8Base64: String, message: String): String {
        val privBytes = b64Decoder.decode(privateKeyPkcs8Base64)
        val kf = KeyFactory.getInstance("EC")
        val privKey: PrivateKey = kf.generatePrivate(PKCS8EncodedKeySpec(privBytes))
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privKey)
        sig.update(message.toByteArray(Charsets.UTF_8))
        return b64Encoder.encodeToString(sig.sign())
    }

    fun verify(publicKeySpkiBase64: String, message: String, signatureBase64: String): Boolean {
        return try {
            val pubBytes = b64Decoder.decode(publicKeySpkiBase64)
            val kf = KeyFactory.getInstance("EC")
            val pubKey: PublicKey = kf.generatePublic(X509EncodedKeySpec(pubBytes))
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(pubKey)
            sig.update(message.toByteArray(Charsets.UTF_8))
            sig.verify(b64Decoder.decode(signatureBase64))
        } catch (_: Exception) {
            false
        }
    }
}
