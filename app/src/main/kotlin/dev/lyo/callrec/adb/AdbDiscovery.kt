// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

object AdbDiscovery {
    const val PAIRING_SERVICE = "_adb-tls-pairing._tcp."
    const val CONNECT_SERVICE = "_adb-tls-connect._tcp."

    data class Endpoint(val host: String, val port: Int)

    suspend fun discoverPairing(context: Context): Endpoint? = discover(context, PAIRING_SERVICE)
    suspend fun discoverConnect(context: Context): Endpoint? = discover(context, CONNECT_SERVICE)

    private suspend fun discover(context: Context, serviceType: String): Endpoint? {
        val appContext = context.applicationContext
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = wifi?.createMulticastLock("androcord-adb")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        try {
            return withTimeoutOrNull(9_000L) {
                suspendCancellableCoroutine { continuation ->
                    val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
                    val done = AtomicBoolean(false)

                    fun finish(endpoint: Endpoint?) {
                        if (done.compareAndSet(false, true)) {
                            if (continuation.isActive) continuation.resume(endpoint)
                        }
                    }

                    val resolveListener = object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            val host = serviceInfo.host?.hostAddress ?: "127.0.0.1"
                            finish(Endpoint(host, serviceInfo.port))
                        }
                    }

                    val discoveryListener = object : NsdManager.DiscoveryListener {
                        override fun onDiscoveryStarted(regType: String) = Unit
                        override fun onServiceFound(service: NsdServiceInfo) {
                            if (service.serviceType == serviceType || service.serviceType == serviceType.trimEnd('.')) {
                                runCatching { nsd.resolveService(service, resolveListener) }
                            }
                        }
                        override fun onServiceLost(service: NsdServiceInfo) = Unit
                        override fun onDiscoveryStopped(serviceType: String) = Unit
                        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = finish(null)
                        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                    }

                    continuation.invokeOnCancellation {
                        runCatching { nsd.stopServiceDiscovery(discoveryListener) }
                    }
                    runCatching {
                        nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
                    }.onFailure { finish(null) }
                }
            }
        } finally {
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }
}
