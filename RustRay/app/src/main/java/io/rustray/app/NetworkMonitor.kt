package io.rustray.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import java.net.Inet4Address

/**
 * Process-scoped observer for non-VPN Wi-Fi and cellular connectivity.
 * Registered once from the UI process and intentionally not tied to an Activity lifecycle.
 */
internal object NetworkMonitor {
    private data class NetworkState(
        val interfaceName: String,
        val type: String,
        val ip: String,
        val dns: String,
    )

    private val lock = Any()
    private val states = mutableMapOf<Network, NetworkState>()
    private var registrationAttempted = false

    fun register(context: Context) {
        val appContext = context.applicationContext
        synchronized(lock) {
            if (registrationAttempted) return
            registrationAttempted = true
        }

        val manager = appContext.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            EventLog.info("NETWORK", "Network down")
            return
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updateNetwork(appContext, manager, network)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                updateNetwork(appContext, manager, network, networkCapabilities)
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties,
            ) {
                updateNetwork(appContext, manager, network, linkProperties = linkProperties)
            }

            override fun onLost(network: Network) {
                val previous = synchronized(lock) { states.remove(network) }
                    ?: return
                EventLog.info(
                    "NETWORK",
                    "Network down ${previous.interfaceName} (${previous.type})",
                )
            }
        }

        try {
            manager.registerNetworkCallback(request, callback)
        } catch (error: RuntimeException) {
            EventLog.exception("NETWORK", "Network callback registration failed", error)
            return
        }

        val hasInitialNetwork = manager.allNetworks.any { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@any false
            isEligible(capabilities) && networkType(appContext, capabilities) != null
        }
        if (!hasInitialNetwork) {
            EventLog.info("NETWORK", "Network down")
        }
    }

    private fun updateNetwork(
        context: Context,
        manager: ConnectivityManager,
        network: Network,
        capabilities: NetworkCapabilities? = manager.getNetworkCapabilities(network),
        linkProperties: LinkProperties? = manager.getLinkProperties(network),
    ) {
        if (capabilities == null || !isEligible(capabilities)) return
        val type = networkType(context, capabilities) ?: return
        val properties = linkProperties ?: return
        val interfaceName = properties.interfaceName?.takeIf { it.isNotBlank() } ?: return

        val ip = properties.linkAddresses.asSequence()
            .map { it.address }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .firstOrNull { it is Inet4Address }
            ?: properties.linkAddresses.asSequence()
                .map { it.address }
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        val ipText = ip?.hostAddress?.substringBefore('%') ?: "unknown"
        val dnsText = properties.dnsServers
            .map { it.hostAddress.substringBefore('%') }
            .distinct()
            .joinToString(", ")
            .ifBlank { "none" }

        val current = NetworkState(interfaceName, type, ipText, dnsText)
        val shouldLog = synchronized(lock) {
            val previous = states.put(network, current)
            previous == null || previous.ip != current.ip || previous.dns != current.dns
        }
        if (shouldLog) {
            EventLog.info(
                "NETWORK",
                "Network up $interfaceName ($type), IP: $ipText · DNS: $dnsText",
            )
        }
    }

    private fun isEligible(capabilities: NetworkCapabilities): Boolean =
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

    private fun networkType(context: Context, capabilities: NetworkCapabilities): String? =
        when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val carrier = runCatching {
                    context.getSystemService(TelephonyManager::class.java)
                        ?.networkOperatorName
                        ?.trim()
                        .orEmpty()
                }.getOrDefault("")
                if (carrier.isBlank()) "Mobile" else "Mobile $carrier"
            }
            else -> null
        }
}
