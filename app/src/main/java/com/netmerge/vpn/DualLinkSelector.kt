package com.netmerge.vpn

import android.net.*
import java.net.*

enum class LinkPreference { WIFI, CELLULAR, FAILOVER }

class DualLinkSelector(private val cm: ConnectivityManager) {
    @Volatile var wifi: Network? = null
    @Volatile var cellular: Network? = null

    private val wifiCb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { wifi = n }
        override fun onLost(n: Network) { if (wifi == n) wifi = null }
    }
    private val cellCb = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { cellular = n }
        override fun onLost(n: Network) { if (cellular == n) cellular = null }
    }

    fun start() {
        val w = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        val c = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        cm.registerNetworkCallback(w, wifiCb)
        cm.registerNetworkCallback(c, cellCb)
    }

    fun stop() {
        runCatching { cm.unregisterNetworkCallback(wifiCb) }
        runCatching { cm.unregisterNetworkCallback(cellCb) }
        wifi = null; cellular = null
    }

    fun candidates(pref: LinkPreference) = when (pref) {
        LinkPreference.WIFI -> listOfNotNull(wifi, cellular)
        LinkPreference.CELLULAR -> listOfNotNull(cellular, wifi)
        LinkPreference.FAILOVER -> listOfNotNull(wifi ?: cellular, cellular ?: wifi).distinct()
    }
}

fun android.net.VpnService.connectProtectedSocket(
    selector: DualLinkSelector, host: String, port: Int,
    pref: LinkPreference = LinkPreference.WIFI, timeoutMs: Int = 5000
): Socket {
    val targets = selector.candidates(pref)
    require(targets.isNotEmpty()) { "No active network" }
    var last: Exception? = null
    for (net in targets) {
        val s = Socket()
        try {
            check(protect(s)) { "protect failed" }
            net.bindSocket(s)
            s.connect(InetSocketAddress(host, port), timeoutMs)
            return s
        } catch (e: Exception) { runCatching { s.close() }; last = e }
    }
    throw last ?: IllegalStateException("Connect failed")
}
