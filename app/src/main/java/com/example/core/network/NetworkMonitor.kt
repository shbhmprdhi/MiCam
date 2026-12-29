package com.example.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

data class NetworkStatus(
    val softApInterface: String = "wlan1",
    val softApIpv4: String = "Not detected",
    val softApSubnet: String = "RFC 1918 pending",
    val softApBroadcastIp: String = "",
    val softApPrefixLength: Int = 24,
    val softApInetAddress: Inet4Address? = null,
    val upstreamConnected: Boolean = false,
    val upstreamValidated: Boolean = false,
    val upstreamUnmetered: Boolean = false,
    val upstreamLabel: String = "No upstream",
    val upstreamNetwork: Network? = null,
    val allLocalInterfaces: List<String> = emptyList()
)

/**
 * Enumerates live RFC 1918 SoftAP IPv4/subnet/broadcast (e.g., wlan1/ap0) separately from
 * validated unmetered internet upstream via ConnectivityManager.NetworkCallback.
 * NEVER calls bindProcessToNetwork().
 */
class NetworkMonitor(context: Context) {

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _status = MutableStateFlow(NetworkStatus())
    val status: StateFlow<NetworkStatus> = _status.asStateFlow()

    private var lastLoggedSummary: String = ""

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshState(network)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            refreshState(network, caps)
        }

        override fun onLost(network: Network) {
            refreshState(null)
        }
    }

    private var registered = false

    fun start() {
        if (registered) return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(req, callback)
            registered = true
        }
        refreshState(cm.activeNetwork)
    }

    fun stop() {
        if (!registered) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
    }

    fun refreshNow() {
        refreshState(cm.activeNetwork)
    }

    /**
     * Fast IO-only pre-warm of wlan1/ap0 IPv4 + subnet in parallel with Tink decryption.
     */
    fun prewarmSoftAp(): NetworkStatus {
        refreshState(cm.activeNetwork)
        val current = _status.value
        if (current.softApInetAddress != null) {
            com.example.core.data.StartupPerfTracker.markWlanReady(current.softApInterface, current.softApIpv4)
        }
        return current
    }

    private fun refreshState(candidate: Network?, knownCaps: NetworkCapabilities? = null) {
        val info = enumerateRfc1918Interfaces()
        val net = candidate ?: cm.activeNetwork
        val caps = knownCaps ?: net?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }

        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val isUnmetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
        val transportLabel = when {
            caps == null -> "Offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && isUnmetered -> "Wi-Fi (Unmetered)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi (Metered)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular 5G"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }

        val updated = NetworkStatus(
            softApInterface = info.primaryName,
            softApIpv4 = info.primaryIp,
            softApSubnet = info.subnet,
            softApBroadcastIp = info.broadcastIp,
            softApPrefixLength = info.prefixLen,
            softApInetAddress = info.inetAddress,
            upstreamConnected = hasInternet,
            upstreamValidated = isValidated,
            upstreamUnmetered = isUnmetered,
            upstreamLabel = transportLabel,
            upstreamNetwork = if (hasInternet && isValidated) net else null,
            allLocalInterfaces = info.all
        )
        _status.value = updated

        val summary = "${info.primaryName} ${info.primaryIp}/${info.prefixLen} bcast=${info.broadcastIp.ifBlank { "none" }} | upstream=$transportLabel(val=$isValidated)"
        if (summary != lastLoggedSummary) {
            lastLoggedSummary = summary
            if (info.inetAddress != null) {
                ConnectionTraceLog.ok(
                    TraceTag.NET,
                    "LAN iface ${info.primaryName} ${info.primaryIp}/${info.prefixLen} bcast=${info.broadcastIp} | upstream=$transportLabel | all=${info.all.joinToString()}"
                )
            } else {
                ConnectionTraceLog.warn(
                    TraceTag.NET,
                    "No RFC 1918 SoftAP iface up (wlan1/ap0) | upstream=$transportLabel"
                )
            }
        }
    }

    private data class InterfaceEntry(
        val name: String,
        val ip: String,
        val prefixLen: Int,
        val inetAddress: Inet4Address
    )

    private data class InterfaceInfo(
        val primaryName: String,
        val primaryIp: String,
        val subnet: String,
        val broadcastIp: String,
        val prefixLen: Int,
        val inetAddress: Inet4Address?,
        val all: List<String>
    )

    private fun enumerateRfc1918Interfaces(): InterfaceInfo {
        val entries = mutableListOf<InterfaceEntry>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ifAddr in iface.interfaceAddresses) {
                    val addr = ifAddr.address
                    val host = addr.hostAddress.orEmpty()
                    if (addr is Inet4Address && isRfc1918(host)) {
                        entries.add(
                            InterfaceEntry(
                                name = iface.name,
                                ip = host,
                                prefixLen = ifAddr.networkPrefixLength.toInt().coerceIn(8, 30),
                                inetAddress = addr
                            )
                        )
                    }
                }
            }
        }
        val preferred = entries.firstOrNull {
            val n = it.name.lowercase()
            n.contains("wlan1") || n.contains("ap0") || n.contains("softap") || n.startsWith("ap")
        } ?: entries.firstOrNull { it.name.lowercase().contains("wlan") }
            ?: entries.firstOrNull()

        return if (preferred != null) {
            val subnet = computeCidrSubnet(preferred.ip, preferred.prefixLen)
            val bcast = computeBroadcastIp(preferred.ip, preferred.prefixLen)
            InterfaceInfo(
                primaryName = preferred.name,
                primaryIp = preferred.ip,
                subnet = subnet,
                broadcastIp = bcast,
                prefixLen = preferred.prefixLen,
                inetAddress = preferred.inetAddress,
                all = entries.map { "${it.name}: ${it.ip}/${it.prefixLen}" }
            )
        } else {
            InterfaceInfo(
                primaryName = "wlan1",
                primaryIp = "Unavailable",
                subnet = "No RFC 1918 iface",
                broadcastIp = "",
                prefixLen = 24,
                inetAddress = null,
                all = emptyList()
            )
        }
    }

    private fun isRfc1918(ip: String): Boolean {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return parts[0] == 10 ||
            (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 192 && parts[1] == 168)
    }

    private fun computeCidrSubnet(ip: String, prefixLen: Int): String {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || prefixLen !in 1..32) return "$ip/$prefixLen"
        val ipInt = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
        val mask = if (prefixLen == 32) -1 else -1 shl (32 - prefixLen)
        val net = ipInt and mask
        return "${(net ushr 24) and 0xFF}.${(net ushr 16) and 0xFF}.${(net ushr 8) and 0xFF}.${net and 0xFF}/$prefixLen"
    }

    private fun computeBroadcastIp(ip: String, prefixLen: Int): String {
        val parts = ip.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || prefixLen !in 1..32) return "255.255.255.255"
        val ipInt = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
        val mask = if (prefixLen == 32) -1 else -1 shl (32 - prefixLen)
        val bcast = (ipInt and mask) or mask.inv()
        return "${(bcast ushr 24) and 0xFF}.${(bcast ushr 16) and 0xFF}.${(bcast ushr 8) and 0xFF}.${bcast and 0xFF}"
    }
}
