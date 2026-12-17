package com.camapp.webcam.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

data class DiscoveredDesktop(
    val serviceName: String,
    val hostIp: String,
    val port: Int,
    val desktopId: String,
    val desktopName: String,
    val fingerprint: String
)

/**
 * Local-network-only mDNS/NSD discovery for `_camapp._tcp.` services.
 */
class NsdDiscoveryManager(
    context: Context,
    private val onDesktopFound: (DiscoveredDesktop) -> Unit
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    fun start() {
        stop()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "NSD discovery started for $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("camapp")) return
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "NSD resolve failed: $errorCode")
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val hostAddress = resolved.host?.hostAddress ?: return
                        val attrs = resolved.attributes
                        val desktopId = attrs["id"]?.decodeToString() ?: return
                        val desktopName = attrs["name"]?.decodeToString() ?: resolved.serviceName
                        val fp = attrs["fp"]?.decodeToString() ?: ""

                        onDesktopFound(
                            DiscoveredDesktop(
                                serviceName = resolved.serviceName,
                                hostIp = hostAddress,
                                port = resolved.port,
                                desktopId = desktopId,
                                desktopName = desktopName,
                                fingerprint = fp
                            )
                        )
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "NSD start failed: $errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        discoveryListener = listener
        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start NSD", e)
        }
    }

    fun stop() {
        val current = discoveryListener ?: return
        discoveryListener = null
        try {
            nsdManager.stopServiceDiscovery(current)
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "CamAppNsd"
        private const val SERVICE_TYPE = "_camapp._tcp."
    }
}
