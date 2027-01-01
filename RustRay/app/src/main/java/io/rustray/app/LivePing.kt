package io.rustray.app

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.InputStream
import java.io.OutputStream
import java.net.IDN
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SNIHostName

data class LivePingSession(
    val configJson: String,
    val port: Int,
    val username: String,
    val password: String,
    val fakeIpPool: String? = null,
    val ipv6Enabled: Boolean = false,
    val ipv6FakeIpPool: String? = null,
)

object LivePingConfig {
    fun inject(json: String, ipv6Enabled: Boolean = false): LivePingSession {
        val root = JSONObject(json)
        val outbounds = root.optJSONArray("outbounds") ?: error("Missing outbounds")
        var tag: String? = null
        for (i in 0 until outbounds.length()) {
            val item = outbounds.optJSONObject(i) ?: continue
            val protocol = item.optString("protocol").lowercase()
            val candidate = item.optString("tag")
            if (candidate == "proxy" || (candidate.isNotBlank() && protocol !in setOf("freedom", "blackhole", "dns", "direct"))) {
                tag = candidate
                if (candidate == "proxy") break
            }
        }
        val outboundTag = tag ?: error("Missing proxy outbound")
        val fakeIp = root.optJSONObject("dns")?.optJSONObject("fakeIp")
            ?.takeIf { it.optBoolean("enabled", false) }
        val fakeIpPool = fakeIp
            ?.optString("ipv4Pool")
            ?.takeIf { isValidIpv4Cidr(it) }
        val ipv6FakeIpPool = fakeIp
            ?.optString("ipv6Pool")
            ?.takeIf { isValidIpv6Cidr(it) }
        var dnsOutboundTag: String? = null
        if (fakeIpPool != null) {
            val usedTags = (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it)?.optString("tag") }.toSet()
            var candidate = "ping-dns"
            var suffix = 1
            while (candidate in usedTags) candidate = "ping-dns-${suffix++}"
            dnsOutboundTag = candidate
            outbounds.put(
                JSONObject()
                    .put("tag", candidate)
                    .put("protocol", "dns")
                    .put("settings", JSONObject().put("rules", JSONArray().put(JSONObject().put("action", "Hijack")))),
            )
        }
        val port = ServerSocket(0).use { it.localPort }
        val random = SecureRandom()
        fun secret() = ByteArray(20).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val user = secret(); val pass = secret()
        val inbounds = root.optJSONArray("inbounds") ?: JSONArray().also { root.put("inbounds", it) }
        inbounds.put(JSONObject().put("tag", "ping-in").put("protocol", "socks").put("listen", "127.0.0.1").put("port", port)
            .put("settings", JSONObject().put("auth", "password").put("accounts", JSONArray().put(JSONObject().put("user", user).put("pass", pass))).put("udp", false)))
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val rules = routing.optJSONArray("rules") ?: JSONArray().also { routing.put("rules", it) }
        val ordered = JSONArray()
        if (dnsOutboundTag != null) {
            ordered.put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put("ping-in"))
                    .put("port", 53)
                    .put("outboundTag", dnsOutboundTag),
            )
        }
        ordered.put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("ping-in")).put("outboundTag", outboundTag))
        for (i in 0 until rules.length()) ordered.put(rules.get(i))
        routing.put("rules", ordered)
        return LivePingSession(
            root.toString(), port, user, pass, fakeIpPool, ipv6Enabled, ipv6FakeIpPool,
        )
    }

    private fun isValidIpv6Cidr(value: String): Boolean {
        val parts = value.split('/')
        if (parts.size != 2 || !parts[0].contains(':')) return false
        val prefix = parts[1].toIntOrNull() ?: return false
        if (prefix !in 0..128) return false
        return runCatching {
            val address = java.net.InetAddress.getByName(parts[0])
            address is java.net.Inet6Address && address.address.size == 16
        }.getOrDefault(false)
    }

    private fun isValidIpv4Cidr(value: String): Boolean {
        val parts = value.split('/')
        if (parts.size != 2 || ipv4ToLong(parts[0]) == null) return false
        val prefix = parts[1].toIntOrNull() ?: return false
        return prefix in 0..32
    }

    private fun ipv4ToLong(value: String): Long? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull()?.takeIf { octet -> octet in 0..255 } ?: return null }
        return (octets[0].toLong() shl 24) or (octets[1].toLong() shl 16) or
            (octets[2].toLong() shl 8) or octets[3].toLong()
    }
}

class LivePingRunner(private val context: Context, private val session: LivePingSession, private val url: String) {
    private data class PingConnection(val socket: Socket, val input: InputStream, val reader: BufferedReader, val output: OutputStream)
    private data class PingResult(val ip: String?, val code: Int, val elapsedMs: Long, val close: Boolean)

    @Volatile private var active = false
    @Volatile private var connection: PingConnection? = null
    @Volatile private var activeSocket: Socket? = null
    private var connectionTarget: String? = null
    private var resolvedIp: String? = null
    private var fakeIpDisplay: String? = null
    private var resolutionAttempted = false
    private var fakeIpResolutionAttempted = false
    private var fakeIpFallbackLogged = false
    private var requestLogged = false
    private var thread: Thread? = null

    fun start() {
        if (active) return
        active = true
        thread = Thread({
            try {
                while (active) {
                    if (context.getSystemService(PowerManager::class.java)?.isInteractive != false) {
                        if (!requestLogged) {
                            requestLogged = true
                            EventLog.info("PING_SESSION", "Requesting ${safeRequestUrl(url)} (HEAD)")
                        }
                        val result = runCatching { head(url) }.getOrNull()
                        if (active) {
                            if (result == null) EventLog.warning("PING", "Ping failed")
                            else {
                                val ipPart = result.ip?.let { "$it · " }.orEmpty()
                                EventLog.info("PING", "Ping: ${ipPart}status ${result.code} · ${result.elapsedMs} ms")
                            }
                        }
                    }
                    try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
                }
            } finally {
                closeConnection()
            }
        }, "live-ping").apply { isDaemon = true; start() }
    }

    fun stop() {
        active = false
        thread?.interrupt()
        thread = null
        closeConnection()
    }

    private fun safeRequestUrl(raw: String): String {
        val uri = URI(raw)
        val host = uri.host ?: return raw.substringBefore('?').substringBefore('#').substringAfter("://").substringAfter('@')
        val displayHost = if (host.contains(':')) "[$host]" else host
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        return "${uri.scheme}://$displayHost$portPart$path"
    }

    private fun head(raw: String): PingResult {
        val uri = URI(raw)
        val host = uri.host ?: error("Bad URL")
        val tls = uri.scheme.equals("https", true)
        val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        val target = initialTarget(host)
        val current = connection

        if (current == null || current.socket.isClosed) {
            val (fresh, actualTarget) = openFresh(host, port, tls, target)
            if (!active) { fresh.socket.close(); error("Stopped") }
            connection = fresh
            connectionTarget = actualTarget
            try {
                val warmup = exchange(fresh, host, path, measure = false)
                if (warmup.close) error("Keep-alive unavailable")
            } catch (error: Exception) {
                closeConnection()
                throw error
            }
            return try {
                val result = exchange(fresh, host, path, measure = true)
                if (result.close) closeConnection()
                result.copy(ip = resultIp(host))
            } catch (error: Exception) {
                reconnectAndPing(host, port, tls, path, actualTarget)
            }
        }

        return try {
            val result = exchange(current, host, path, measure = true)
            if (result.close) closeConnection()
            result.copy(ip = resultIp(host))
        } catch (error: Exception) {
            reconnectAndPing(host, port, tls, path, connectionTarget ?: target)
        }
    }

    private fun initialTarget(host: String): String? {
        if (isIpLiteral(host)) return null
        if (!resolutionAttempted) {
            resolutionAttempted = true
            resolvedIp = runCatching { resolveHost(host, ipv6First = session.ipv6Enabled) }.getOrNull()
        }
        if (!fakeIpResolutionAttempted) {
            fakeIpResolutionAttempted = true
            val pool = session.fakeIpPool
            if (pool != null && active) {
                val fakeIp = runCatching { resolveFakeIp(host, pool, ipv6First = session.ipv6Enabled) }
                fakeIpDisplay = fakeIp.getOrNull()
                if (fakeIpDisplay == null && active && !fakeIpFallbackLogged) {
                    fakeIpFallbackLogged = true
                    val reason = fakeIp.exceptionOrNull()?.message ?: "no valid A answer in active IPv4 Fake-IP pool"
                    EventLog.warning("PING", "Fake IP lookup failed ($reason); using real IP")
                }
            }
        }
        return resolvedIp
    }

    private fun resultIp(host: String): String? =
        if (VpnState.isProfileLocked) null
        else if (isIpLiteral(host)) host
        else fakeIpDisplay ?: resolvedIp

    private fun openFresh(
        host: String,
        port: Int,
        tls: Boolean,
        target: String?,
    ): Pair<PingConnection, String?> {
        return try {
            openConnection(host, port, tls, target ?: host) to target
        } catch (first: Exception) {
            if (target == null || isIpLiteral(host)) throw first
            val refreshed = runCatching {
                if (target?.contains(':') == true) resolveHost(host, ipv4Only = true)
                else resolveHost(host, ipv6First = session.ipv6Enabled)
            }.getOrNull()
            if (refreshed != null) resolvedIp = refreshed
            val actualTarget = refreshed ?: resolvedIp
            openConnection(host, port, tls, actualTarget ?: host) to actualTarget
        }
    }

    private fun reconnectAndPing(
        host: String,
        port: Int,
        tls: Boolean,
        path: String,
        target: String?,
    ): PingResult {
        closeConnection()
        val (fresh, actualTarget) = openFresh(host, port, tls, target)
        if (!active) { fresh.socket.close(); error("Stopped") }
        connection = fresh
        connectionTarget = actualTarget
        return try {
            val warmup = exchange(fresh, host, path, measure = false)
            if (warmup.close) error("Keep-alive unavailable")
            val result = exchange(fresh, host, path, measure = true)
            if (result.close) closeConnection()
            result.copy(ip = resultIp(host))
        } catch (error: Exception) {
            closeConnection()
            throw error
        }
    }

    private fun resolveFakeIp(host: String, pool: String, ipv6First: Boolean): String {
        if (!active) error("Stopped")
        val queryTypes = if (ipv6First) listOf(DNS_TYPE_AAAA, DNS_TYPE_A) else listOf(DNS_TYPE_A)
        var lastFailure: String? = null
        for (queryType in queryTypes) {
            val dns = try {
                openConnection(DNS_ANCHOR, 53, false, DNS_ANCHOR, 3_000)
            } catch (error: Exception) {
                lastFailure = error.message
                continue
            }
            try {
                val id = SecureRandom().nextInt(0x10000)
                val query = buildDnsQuery(host, id, queryType)
                dns.output.write((query.size shr 8) and 0xff)
                dns.output.write(query.size and 0xff)
                dns.output.write(query)
                dns.output.flush()

                val length = exact(dns.input, 2)
                val responseLength = ((length[0].toInt() and 0xff) shl 8) or (length[1].toInt() and 0xff)
                if (responseLength !in 12..4096) error("invalid DNS-over-TCP response length")
                val response = exact(dns.input, responseLength)
                val address = parseFakeIpAnswer(response, id, host, pool, session.ipv6FakeIpPool, queryType)
                if (address != null) return address
            } catch (error: Exception) {
                lastFailure = error.message
            } finally {
                runCatching { dns.socket.close() }
                if (activeSocket === dns.socket) activeSocket = null
            }
            if (!active) error("Stopped")
        }
        error(lastFailure ?: "DNS A/AAAA answers are missing or outside the active Fake-IP pool")
    }

    private fun buildDnsQuery(host: String, id: Int, queryType: Int): ByteArray {
        val ascii = IDN.toASCII(host.trimEnd('.'), IDN.USE_STD3_ASCII_RULES)
        if (ascii.isBlank() || ascii.length > 253) error("invalid ping hostname")
        val bytes = java.io.ByteArrayOutputStream()
        fun writeShort(value: Int) {
            bytes.write((value shr 8) and 0xff)
            bytes.write(value and 0xff)
        }
        writeShort(id)
        writeShort(0x0100)
        writeShort(1)
        writeShort(0)
        writeShort(0)
        writeShort(0)
        for (label in ascii.split('.')) {
            val encoded = label.toByteArray(StandardCharsets.US_ASCII)
            if (encoded.isEmpty() || encoded.size > 63) error("invalid DNS label")
            bytes.write(encoded.size)
            bytes.write(encoded)
        }
        bytes.write(0)
        writeShort(queryType)
        writeShort(1)
        return bytes.toByteArray()
    }

    private fun parseFakeIpAnswer(
        message: ByteArray,
        id: Int,
        host: String,
        pool: String,
        ipv6Pool: String?,
        queryType: Int,
    ): String? {
        if (message.size < 12) return null
        fun u16(offset: Int): Int {
            if (offset < 0 || offset + 1 >= message.size) error("truncated DNS response")
            return ((message[offset].toInt() and 0xff) shl 8) or (message[offset + 1].toInt() and 0xff)
        }
        if (u16(0) != id) error("DNS response ID mismatch")
        val flags = u16(2)
        if ((flags and 0x8000) == 0 || (flags and 0x7800) != 0 || (flags and 0x0200) != 0) error("invalid DNS response flags")
        if ((flags and 0x000f) != 0) error("DNS response error code ${flags and 0x000f}")
        if (u16(4) != 1) error("unexpected DNS question count")
        val question = decodeDnsName(message, 12)
        var offset = question.second
        if (offset + 4 > message.size) error("truncated DNS question")
        if (!question.first.equals(host.trimEnd('.'), ignoreCase = true) ||
            u16(offset) != queryType || u16(offset + 2) != 1
        ) error("DNS response question mismatch")
        offset += 4

        repeat(u16(6).coerceAtMost(256)) {
            val next = decodeDnsName(message, offset).second
            if (next + 10 > message.size) error("truncated DNS answer")
            val type = u16(next)
            val recordClass = u16(next + 2)
            val dataLength = u16(next + 8)
            val dataOffset = next + 10
            if (dataOffset + dataLength > message.size) error("truncated DNS answer data")
            if (type == DNS_TYPE_A && queryType == DNS_TYPE_A && recordClass == 1 && dataLength == 4) {
                val address = (0..3).joinToString(".") { index ->
                    (message[dataOffset + index].toInt() and 0xff).toString()
                }
                if (isInIpv4Pool(address, pool)) return address
            } else if (
                type == DNS_TYPE_AAAA && queryType == DNS_TYPE_AAAA &&
                recordClass == 1 && dataLength == 16 && ipv6Pool != null
            ) {
                val addressBytes = message.copyOfRange(dataOffset, dataOffset + 16)
                if (isInIpv6Pool(addressBytes, ipv6Pool)) {
                    return java.net.InetAddress.getByAddress(addressBytes).hostAddress
                }
            }
            offset = dataOffset + dataLength
        }
        return null
    }

    private fun decodeDnsName(message: ByteArray, start: Int): Pair<String, Int> {
        val labels = mutableListOf<String>()
        var cursor = start
        var nextOffset = -1
        var jumps = 0
        while (true) {
            if (cursor !in message.indices) error("truncated DNS name")
            val length = message[cursor].toInt() and 0xff
            when (length and 0xc0) {
                0xc0 -> {
                    if (cursor + 1 >= message.size) error("truncated DNS pointer")
                    val pointer = ((length and 0x3f) shl 8) or (message[cursor + 1].toInt() and 0xff)
                    if (pointer !in message.indices || ++jumps > 32) error("invalid DNS compression pointer")
                    if (nextOffset < 0) nextOffset = cursor + 2
                    cursor = pointer
                }
                0x00 -> {
                    cursor++
                    if (length == 0) return labels.joinToString(".") to if (nextOffset >= 0) nextOffset else cursor
                    if (length > 63 || cursor + length > message.size) error("invalid DNS label length")
                    labels += String(message, cursor, length, StandardCharsets.US_ASCII)
                    cursor += length
                }
                else -> error("invalid DNS label type")
            }
        }
    }

    private fun isInIpv6Pool(address: ByteArray, pool: String): Boolean {
        if (address.size != 16) return false
        val parts = pool.split('/')
        if (parts.size != 2) return false
        val prefix = parts[1].toIntOrNull()?.takeIf { it in 0..128 } ?: return false
        val network = parseIpv6(parts[0])?.takeIf { it.size == 16 } ?: return false
        for (bit in 0 until prefix) {
            val index = bit / 8
            val mask = 1 shl (7 - bit % 8)
            if ((address[index].toInt() and mask) != (network[index].toInt() and mask)) return false
        }
        return true
    }

    private fun isInIpv4Pool(address: String, pool: String): Boolean {
        val addressValue = ipv4ToLong(address) ?: return false
        val parts = pool.split('/')
        if (parts.size != 2) return false
        val network = ipv4ToLong(parts[0]) ?: return false
        val prefix = parts[1].toIntOrNull()?.takeIf { it in 0..32 } ?: return false
        val mask = if (prefix == 0) 0L else (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        return (addressValue and mask) == (network and mask)
    }

    private fun ipv4ToLong(value: String): Long? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull()?.takeIf { octet -> octet in 0..255 } ?: return null }
        return (octets[0].toLong() shl 24) or (octets[1].toLong() shl 16) or
            (octets[2].toLong() shl 8) or octets[3].toLong()
    }

    private fun resolveHost(host: String, ipv6First: Boolean = false, ipv4Only: Boolean = false): String? {
        if (!active || isIpLiteral(host)) return null
        val queryTypes = when {
            ipv4Only -> listOf(DNS_TYPE_A)
            ipv6First -> listOf(DNS_TYPE_AAAA, DNS_TYPE_A)
            else -> listOf(DNS_TYPE_A)
        }
        for (queryType in queryTypes) {
            val address = runCatching { resolveHostType(host, queryType) }.getOrNull()
            if (address != null) return address
        }
        return null
    }

    private fun resolveHostType(host: String, queryType: Int): String? {
        val dns = openConnection("dns.google", 443, true, "dns.google", 3_000)
        try {
            val query = java.net.URLEncoder.encode(host, "UTF-8")
            val typeName = if (queryType == DNS_TYPE_AAAA) "AAAA" else "A"
            dns.output.write(
                "GET /resolve?name=$query&type=$typeName HTTP/1.1\r\nHost: dns.google\r\nConnection: close\r\nAccept: application/dns-json\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII),
            )
            dns.output.flush()
            val status = dns.reader.readLine() ?: throw java.io.EOFException()
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: error("DNS HTTP status")
            var contentLength: Int? = null
            var chunked = false
            while (true) {
                val header = dns.reader.readLine() ?: throw java.io.EOFException()
                if (header.isEmpty()) break
                when (header.substringBefore(':').trim().lowercase()) {
                    "content-length" -> contentLength = header.substringAfter(':').trim().toIntOrNull()
                    "transfer-encoding" -> chunked = header.substringAfter(':').contains("chunked", true)
                }
            }
            if (code !in 200..299) return null
            val body = when {
                chunked -> readChunkedBody(dns.reader)
                contentLength != null -> buildString {
                    repeat(contentLength!!.coerceAtLeast(0)) {
                        val char = dns.reader.read()
                        if (char < 0) throw java.io.EOFException()
                        append(char.toChar())
                    }
                }
                else -> dns.reader.readText()
            }
            val answers = JSONObject(body).optJSONArray("Answer") ?: return null
            for (i in 0 until answers.length()) {
                val answer = answers.optJSONObject(i) ?: continue
                val address = answer.optString("data")
                if (answer.optInt("type") == queryType &&
                    (if (queryType == DNS_TYPE_AAAA) parseIpv6(address) != null else isIpv4(address))
                ) return address
            }
            return null
        } finally {
            runCatching { dns.socket.close() }
            if (activeSocket === dns.socket) activeSocket = null
        }
    }

    private fun readChunkedBody(reader: BufferedReader): String {
        val body = StringBuilder()
        while (true) {
            val sizeLine = reader.readLine() ?: throw java.io.EOFException()
            val size = sizeLine.substringBefore(';').trim().toInt(16)
            if (size == 0) {
                while (reader.readLine()?.isNotEmpty() == true) Unit
                break
            }
            repeat(size) {
                val char = reader.read()
                if (char < 0) throw java.io.EOFException()
                body.append(char.toChar())
            }
            reader.readLine()
        }
        return body.toString()
    }

    private fun openConnection(
        host: String,
        port: Int,
        tls: Boolean,
        connectAddress: String = host,
        timeoutMs: Int = 5_000,
    ): PingConnection {
        if (!active) error("Stopped")
        val raw = Socket()
        activeSocket = raw
        try {
            raw.connect(java.net.InetSocketAddress("127.0.0.1", session.port), timeoutMs)
            raw.soTimeout = timeoutMs
            val input = raw.getInputStream()
            val output = raw.getOutputStream()
            output.write(byteArrayOf(5, 1, 2)); output.flush()
            val greeting = exact(input, 2)
            if (greeting[1].toInt() != 2) error("SOCKS method")
            val user = session.username.toByteArray(StandardCharsets.UTF_8)
            val pass = session.password.toByteArray(StandardCharsets.UTF_8)
            output.write(byteArrayOf(1, user.size.toByte())); output.write(user); output.write(pass.size); output.write(pass)
            output.flush()
            if (exact(input, 2)[1].toInt() != 0) error("SOCKS auth")

            val ipv4Bytes = parseIpv4(connectAddress)
            val ipv6Bytes = parseIpv6(connectAddress)
            when {
                ipv4Bytes != null -> {
                    output.write(byteArrayOf(5, 1, 0, 1))
                    output.write(ipv4Bytes)
                }
                ipv6Bytes != null -> {
                    output.write(byteArrayOf(5, 1, 0, 4))
                    output.write(ipv6Bytes)
                }
                else -> {
                    val hostname = connectAddress.toByteArray(StandardCharsets.US_ASCII)
                    if (hostname.size > 255) error("Host")
                    output.write(byteArrayOf(5, 1, 0, 3, hostname.size.toByte()))
                    output.write(hostname)
                }
            }
            output.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
            output.flush()
            val reply = exact(input, 4)
            if (reply[1].toInt() != 0) error("SOCKS connect")
            when (reply[3].toInt()) {
                1 -> exact(input, 6)
                3 -> exact(input, exact(input, 1)[0].toInt() + 2)
                4 -> exact(input, 18)
                else -> error("SOCKS reply")
            }

            val transport: Socket = if (tls) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
                ssl.soTimeout = timeoutMs
                ssl.sslParameters = ssl.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    if (!isIpLiteral(host)) serverNames = listOf(SNIHostName(host))
                }
                ssl.startHandshake()
                ssl
            } else raw
            if (!active) { transport.close(); error("Stopped") }
            activeSocket = transport
            return PingConnection(
                transport,
                transport.getInputStream(),
                BufferedReader(InputStreamReader(transport.getInputStream(), StandardCharsets.US_ASCII)),
                transport.getOutputStream(),
            )
        } catch (error: Exception) {
            runCatching { raw.close() }
            if (activeSocket === raw) activeSocket = null
            throw error
        }
    }

    private fun exchange(
        connection: PingConnection,
        host: String,
        path: String,
        measure: Boolean,
    ): PingResult {
        val started = if (measure) System.nanoTime() else 0L
        connection.output.write(
            "HEAD $path HTTP/1.1\r\nHost: $host\r\nConnection: keep-alive\r\n\r\n".toByteArray(StandardCharsets.US_ASCII),
        )
        connection.output.flush()
        val statusLine = connection.reader.readLine() ?: throw java.io.EOFException()
        val received = if (measure) System.nanoTime() else 0L
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: error("HTTP status")
        var close = false
        while (true) {
            val header = connection.reader.readLine() ?: throw java.io.EOFException()
            if (header.isEmpty()) break
            if (header.substringBefore(':').equals("Connection", true) &&
                header.substringAfter(':').trim().equals("close", true)
            ) close = true
        }
        return PingResult(null, code, if (measure) (received - started) / 1_000_000L else 0L, close)
    }

    private fun closeConnection() {
        val old = connection
        connection = null
        connectionTarget = null
        val socket = activeSocket
        activeSocket = null
        runCatching { old?.socket?.close() }
        if (socket !== old?.socket) runCatching { socket?.close() }
    }

    private fun isIpLiteral(host: String): Boolean = isIpv4(host) || parseIpv6(host) != null

    private fun isIpv4(value: String): Boolean = parseIpv4(value) != null

    private fun parseIpv4(value: String): ByteArray? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        if (numbers.any { it !in 0..255 }) return null
        return ByteArray(4) { numbers[it].toByte() }
    }

    private fun parseIpv6(value: String): ByteArray? {
        val unwrapped = value.removePrefix("[").removeSuffix("]")
        if (!unwrapped.contains(':')) return null
        return runCatching {
            java.net.InetAddress.getByName(unwrapped)
                .takeIf { it is java.net.Inet6Address }
                ?.address
                ?.takeIf { it.size == 16 }
        }.getOrNull()
    }

    companion object {
        private const val DNS_ANCHOR = "198.18.0.1"
        private const val DNS_TYPE_A = 1
        private const val DNS_TYPE_AAAA = 28
    }

    private fun exact(input: InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size); var offset = 0
        while (offset < size) { val n = input.read(bytes, offset, size - offset); if (n < 0) throw java.io.EOFException(); offset += n }
        return bytes
    }
}
