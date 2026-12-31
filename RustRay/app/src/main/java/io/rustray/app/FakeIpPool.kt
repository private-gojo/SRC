package io.rustray.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities

object FakeIpPool {
    private const val VPN_ADDRESS = "10.7.0.1"
    private val allowedParents = listOf(
        "10.0.0.0" to 8,
        "172.16.0.0" to 12,
        "192.168.0.0" to 16,
        "198.18.0.0" to 15,
    )

    private data class Ipv4Cidr(val network: Long, val prefix: Int)

    fun isValidCustomCidr(value: String): Boolean {
        val candidate = parseCidr(value, 15..20) ?: return false
        return allowedParents.any { (address, prefix) ->
            val parentNetwork = parseIpv4(address) ?: return@any false
            candidate.prefix >= prefix && (candidate.network and mask(prefix)) == parentNetwork
        }
    }

    fun overlapsCurrentNetwork(context: Context, value: String, preferredNetwork: Network? = null): Boolean {
        val candidate = parseCidr(value, 15..20) ?: return true
        val vpnAddress = parseIpv4(VPN_ADDRESS) ?: return true
        if (contains(candidate, vpnAddress)) return true

        val properties = currentUnderlyingLinkProperties(context, preferredNetwork) ?: return false
        if (properties.linkAddresses.any { link ->
                val address = parseIpv4(link.address.hostAddress.orEmpty()) ?: return@any false
                val prefix = link.prefixLength.coerceIn(0, 32)
                overlaps(candidate, Ipv4Cidr(address and mask(prefix), prefix))
            }
        ) return true

        return properties.dnsServers.any { dns ->
            val address = parseIpv4(dns.hostAddress.orEmpty()) ?: return@any false
            contains(candidate, address)
        }
    }

    private fun currentUnderlyingLinkProperties(context: Context, preferredNetwork: Network?): LinkProperties? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val candidates = mutableListOf<Network>()
        preferredNetwork?.let(candidates::add)
        manager.activeNetwork?.let(candidates::add)
        @Suppress("DEPRECATION")
        candidates.addAll(manager.allNetworks)
        return candidates.distinct().firstNotNullOfOrNull { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) return@firstNotNullOfOrNull null
            manager.getLinkProperties(network)
        }
    }

    private fun parseCidr(value: String, prefixes: IntRange): Ipv4Cidr? {
        val parts = value.trim().split('/')
        if (parts.size != 2) return null
        val address = parseIpv4(parts[0]) ?: return null
        val prefix = parts[1].toIntOrNull()?.takeIf { it in prefixes } ?: return null
        val network = address and mask(prefix)
        if (network != address) return null
        return Ipv4Cidr(network, prefix)
    }

    private fun parseIpv4(value: String): Long? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { part ->
            if (part.isEmpty() || part.any { !it.isDigit() }) return null
            part.toLongOrNull()?.takeIf { it in 0L..255L } ?: return null
        }
        return (octets[0] shl 24) or (octets[1] shl 16) or (octets[2] shl 8) or octets[3]
    }

    private fun mask(prefix: Int): Long = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

    private fun contains(cidr: Ipv4Cidr, address: Long): Boolean =
        (address and mask(cidr.prefix)) == cidr.network

    private fun overlaps(first: Ipv4Cidr, second: Ipv4Cidr): Boolean =
        contains(first, second.network) || contains(second, first.network)
}
