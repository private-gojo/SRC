package io.rustray.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import org.xrayrust.mobile.XrayTunInterface
import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress

object FakeIpPool {
    private const val VPN_ADDRESS = "10.7.0.1"
    private val allowedParents = listOf(
        "10.0.0.0" to 8,
        "172.16.0.0" to 12,
        "192.168.0.0" to 16,
        "198.18.0.0" to 15,
    )

    private data class Ipv4Cidr(val network: Long, val prefix: Int)
    private data class Ipv6Cidr(val network: BigInteger, val prefix: Int)

    fun isValidCustomCidr(value: String): Boolean =
        isValidIpv4Cidr(value) || isValidIpv6Cidr(value)

    fun isValidIpv4Cidr(value: String): Boolean {
        val candidate = parseIpv4Cidr(value) ?: return false
        return allowedParents.any { (address, prefix) ->
            val parentNetwork = parseIpv4(address) ?: return@any false
            candidate.prefix >= prefix && (candidate.network and mask4(prefix)) == parentNetwork
        }
    }

    fun isValidIpv6Cidr(value: String): Boolean {
        val candidate = parseIpv6Cidr(value) ?: return false
        val uniqueLocal = parseIpv6("fc00::") ?: return false
        val benchmark = parseIpv6("2001:2::") ?: return false
        val inUniqueLocal = candidate.prefix >= 7 &&
            (candidate.network and mask6(7)) == (uniqueLocal and mask6(7))
        val inBenchmark = candidate.prefix >= 48 &&
            (candidate.network and mask6(48)) == (benchmark and mask6(48))
        if (!inUniqueLocal && !inBenchmark) return false
        val reservedAddress = parseIpv6(XrayTunInterface.IPV6_ADDRESS) ?: return false
        return !contains(candidate, reservedAddress)
    }

    fun overlapsCurrentNetwork(context: Context, value: String, preferredNetwork: Network? = null): Boolean {
        val candidate = parseIpv4Cidr(value)
        if (candidate == null) {
            val ipv6 = parseIpv6Cidr(value) ?: return true
            val reservedAddress = parseIpv6(XrayTunInterface.IPV6_ADDRESS) ?: return true
            return contains(ipv6, reservedAddress)
        }
        val vpnAddress = parseIpv4(VPN_ADDRESS) ?: return true
        if (contains(candidate, vpnAddress)) return true

        val properties = currentUnderlyingLinkProperties(context, preferredNetwork) ?: return false
        if (properties.linkAddresses.any { link ->
                val address = parseIpv4(link.address.hostAddress.orEmpty()) ?: return@any false
                val prefix = link.prefixLength.coerceIn(0, 32)
                overlaps(candidate, Ipv4Cidr(address and mask4(prefix), prefix))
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

    private fun parseIpv4Cidr(value: String): Ipv4Cidr? {
        val parts = value.trim().split('/')
        if (parts.size != 2) return null
        val address = parseIpv4(parts[0]) ?: return null
        val prefix = parts[1].toIntOrNull()?.takeIf { it in 15..20 } ?: return null
        val network = address and mask4(prefix)
        if (network != address) return null
        return Ipv4Cidr(network, prefix)
    }

    private fun parseIpv6Cidr(value: String): Ipv6Cidr? {
        val parts = value.trim().split('/')
        if (parts.size != 2) return null
        val address = parseIpv6(parts[0]) ?: return null
        val prefix = parts[1].toIntOrNull()?.takeIf { it in 48..116 } ?: return null
        val network = address and mask6(prefix)
        if (network != address) return null
        return Ipv6Cidr(network, prefix)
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

    private fun parseIpv6(value: String): BigInteger? {
        if (':' !in value || '%' in value) return null
        val address = runCatching { InetAddress.getByName(value) }.getOrNull() as? Inet6Address ?: return null
        return BigInteger(1, address.address)
    }

    private fun mask4(prefix: Int): Long =
        if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

    private fun mask6(prefix: Int): BigInteger =
        BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE).shiftRight(128 - prefix).shiftLeft(128 - prefix)

    private fun contains(cidr: Ipv4Cidr, address: Long): Boolean =
        (address and mask4(cidr.prefix)) == cidr.network

    private fun contains(cidr: Ipv6Cidr, address: BigInteger): Boolean =
        (address and mask6(cidr.prefix)) == cidr.network

    private fun overlaps(first: Ipv4Cidr, second: Ipv4Cidr): Boolean =
        contains(first, second.network) || contains(second, first.network)
}
