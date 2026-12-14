package com.vantagecontrol.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

data class FoundController(val name: String, val host: String, val tls: Boolean)

/**
 * Finds controllers on the LAN by mDNS, using the same service types the Home Assistant
 * integration listens for: _secure_aci._tcp (TLS) and _aci._tcp (plain).
 * Emits each controller as it is resolved. Collection stops discovery.
 */
fun discoverControllers(ctx: Context): Flow<FoundController> = callbackFlow {
    val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    val listeners = mutableListOf<NsdManager.DiscoveryListener>()
    val resolveExecutor = Executors.newSingleThreadExecutor()
    // Before Android 14 only one resolve may run at a time (else FAILURE_ALREADY_ACTIVE).
    val resolving = Semaphore(1)

    fun resolve(info: NsdServiceInfo, tls: Boolean) {
        val acquired = try {
            resolving.tryAcquire(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            return // discovery stopped
        }
        if (!acquired) return
        val done = { r: NsdServiceInfo ->
            @Suppress("DEPRECATION")
            val addrs = if (Build.VERSION.SDK_INT >= 34) r.hostAddresses else listOfNotNull(r.host)
            val host = (addrs.firstOrNull { it is java.net.Inet4Address } ?: addrs.firstOrNull())?.hostAddress
            if (host != null) trySend(FoundController(r.serviceName, host, tls))
        }
        try {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, code: Int) {
                    resolving.release(); Log.d(TAG, "resolve failed $code")
                }
                override fun onServiceResolved(si: NsdServiceInfo) { resolving.release(); done(si) }
            })
        } catch (e: Exception) {
            resolving.release()
            Log.d(TAG, "resolve error", e)
        }
    }

    for ((type, tls) in listOf("_secure_aci._tcp" to true, "_aci._tcp" to false)) {
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.d(TAG, "start failed $errorCode") }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) { resolveExecutor.execute { resolve(info, tls) } }
        }
        try {
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l)
            listeners += l
        } catch (e: Exception) {
            Log.d(TAG, "discover error", e)
        }
    }
    awaitClose {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        resolveExecutor.shutdownNow() // queued resolves are dropped; a waiting one returns on interrupt
    }
}

private const val TAG = "Discovery"
