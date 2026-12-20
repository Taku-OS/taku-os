package org.agentos.live.handoff

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build

/** One short browse after a saved address failed, never a permanent background scan. */
@Suppress("DEPRECATION")
internal class Discovery(context: Context, private val service: String, private val found: (String, Int) -> Unit) :
    NsdManager.DiscoveryListener, NsdManager.ResolveListener {
    private val manager = context.getSystemService(NsdManager::class.java)
    fun start() { runCatching { manager.discoverServices("_taku-live._tcp.", NsdManager.PROTOCOL_DNS_SD, this) } }
    fun stop() { runCatching { manager.stopServiceDiscovery(this) } }
    override fun onDiscoveryStarted(type: String) = Unit
    override fun onDiscoveryStopped(type: String) = Unit
    override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
    override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    override fun onServiceLost(info: NsdServiceInfo) = Unit
    override fun onResolveFailed(info: NsdServiceInfo, error: Int) = Unit
    override fun onServiceFound(info: NsdServiceInfo) {
        if (info.serviceName == service) runCatching { manager.resolveService(info, this) }
    }
    override fun onServiceResolved(info: NsdServiceInfo) {
        val ip = if (Build.VERSION.SDK_INT >= 34) {
            info.hostAddresses.mapNotNull { it.hostAddress }.firstOrNull(Wire::local)
        } else info.host?.hostAddress
        if (ip == null) return
        if (info.serviceName == service && Wire.local(ip) && info.port in 1024..65535) found(ip, info.port)
    }
}
