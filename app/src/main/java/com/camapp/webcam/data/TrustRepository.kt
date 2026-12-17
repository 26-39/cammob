package com.camapp.webcam.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.camapp.webcam.crypto.CryptoManager
import com.camapp.webcam.crypto.EcKeyPairEncoded
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class PairedDesktop(
    val desktopId: String,
    val desktopName: String,
    val pubKey: String,
    val fingerprint: String,
    val lastIp: String,
    val lastPort: Int,
    val pairedAt: Long
)

class TrustRepository(context: Context) {
    private val prefs: SharedPreferences = createEncryptedPrefs(context)

    private fun createEncryptedPrefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            "camapp_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun getPhoneId(): String {
        val existing = prefs.getString("phone_id", null)
        if (existing != null) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString("phone_id", created).apply()
        return created
    }

    fun getPhoneName(): String {
        val manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL
        return if (model.startsWith(manufacturer, ignoreCase = true)) model else "$manufacturer $model"
    }

    fun getOrCreateKeyPair(): EcKeyPairEncoded {
        val pub = prefs.getString("ec_pub", null)
        val priv = prefs.getString("ec_priv", null)
        val fp = prefs.getString("ec_fp", null)
        if (pub != null && priv != null && fp != null) {
            return EcKeyPairEncoded(pub, priv, fp)
        }
        val generated = CryptoManager.generateEcP256KeyPair()
        prefs.edit()
            .putString("ec_pub", generated.publicKeySpkiBase64)
            .putString("ec_priv", generated.privateKeyPkcs8Base64)
            .putString("ec_fp", generated.fingerprint)
            .apply()
        return generated
    }

    fun isAllowLaptopAccess(): Boolean = prefs.getBoolean("allow_laptop_access", false)

    fun setAllowLaptopAccess(allowed: Boolean) {
        prefs.edit().putBoolean("allow_laptop_access", allowed).apply()
    }

    fun getPairedDesktops(): List<PairedDesktop> {
        val raw = prefs.getString("paired_desktops", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val list = mutableListOf<PairedDesktop>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(
                PairedDesktop(
                    desktopId = obj.getString("desktopId"),
                    desktopName = obj.getString("desktopName"),
                    pubKey = obj.getString("pubKey"),
                    fingerprint = obj.getString("fingerprint"),
                    lastIp = obj.optString("lastIp", ""),
                    lastPort = obj.optInt("lastPort", 0),
                    pairedAt = obj.optLong("pairedAt", 0L)
                )
            )
        }
        return list
    }

    fun findDesktop(desktopId: String): PairedDesktop? =
        getPairedDesktops().firstOrNull { it.desktopId == desktopId }

    fun savePairedDesktop(desktop: PairedDesktop) {
        val updated = getPairedDesktops().filterNot { it.desktopId == desktop.desktopId }.toMutableList()
        updated.add(0, desktop)
        persistDesktops(updated)
    }

    fun updateDesktopEndpoint(desktopId: String, ip: String, port: Int) {
        val updated = getPairedDesktops().map {
            if (it.desktopId == desktopId) it.copy(lastIp = ip, lastPort = port) else it
        }
        persistDesktops(updated)
    }

    fun removePairedDesktop(desktopId: String) {
        persistDesktops(getPairedDesktops().filterNot { it.desktopId == desktopId })
    }

    private fun persistDesktops(list: List<PairedDesktop>) {
        val arr = JSONArray()
        for (d in list) {
            arr.put(
                JSONObject().apply {
                    put("desktopId", d.desktopId)
                    put("desktopName", d.desktopName)
                    put("pubKey", d.pubKey)
                    put("fingerprint", d.fingerprint)
                    put("lastIp", d.lastIp)
                    put("lastPort", d.lastPort)
                    put("pairedAt", d.pairedAt)
                }
            )
        }
        prefs.edit().putString("paired_desktops", arr.toString()).apply()
    }
}
