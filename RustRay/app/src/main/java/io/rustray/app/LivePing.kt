package io.rustray.app

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SNIHostName

data class LivePingSession(val configJson: String, val port: Int, val username: String, val password: String)

object LivePingConfig {
    fun inject(json: String): LivePingSession {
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
        val port = ServerSocket(0).use { it.localPort }
        val random = SecureRandom()
        fun secret() = ByteArray(20).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val user = secret(); val pass = secret()
        val inbounds = root.optJSONArray("inbounds") ?: JSONArray().also { root.put("inbounds", it) }
        inbounds.put(JSONObject().put("tag", "ping-in").put("protocol", "socks").put("listen", "127.0.0.1").put("port", port)
            .put("settings", JSONObject().put("auth", "password").put("accounts", JSONArray().put(JSONObject().put("user", user).put("pass", pass))).put("udp", false)))
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val rules = routing.optJSONArray("rules") ?: JSONArray().also { routing.put("rules", it) }
        val ordered = JSONArray().put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("ping-in")).put("outboundTag", outboundTag))
        for (i in 0 until rules.length()) ordered.put(rules.get(i))
        routing.put("rules", ordered)
        return LivePingSession(root.toString(), port, user, pass)
    }
}

class LivePingRunner(private val context: Context, private val session: LivePingSession, private val url: String) {
    private data class PingConnection(val socket: Socket, val reader: BufferedReader, val output: OutputStream)
    private data class PingResult(val ip: String?, val code: Int, val elapsedMs: Long, val close: Boolean)

    @Volatile private var active = false
    @Volatile private var connection: PingConnection? = null
    @Volatile private var activeSocket: Socket? = null
    private var connectionTarget: String? = null
    private var resolvedIp: String? = null
    private var resolutionAttempted = false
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
            resolvedIp = runCatching { resolveHost(host) }.getOrNull()
        }
        return resolvedIp
    }

    private fun resultIp(host: String): String? = if (VpnState.isProfileLocked) null else if (isIpLiteral(host)) host else resolvedIp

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
            val refreshed = runCatching { resolveHost(host) }.getOrNull()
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

    private fun resolveHost(host: String): String? {
        if (!active || isIpLiteral(host)) return null
        val dns = openConnection("dns.google", 443, true, "dns.google", 3_000)
        try {
            val query = java.net.URLEncoder.encode(host, "UTF-8")
            dns.output.write(
                "GET /resolve?name=$query&type=A HTTP/1.1\r\nHost: dns.google\r\nConnection: close\r\nAccept: application/dns-json\r\n\r\n"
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
                if (answer.optInt("type") == 1 && isIpv4(address)) return address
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

            val ipBytes = parseIpv4(connectAddress)
            if (ipBytes != null) {
                output.write(byteArrayOf(5, 1, 0, 1))
                output.write(ipBytes)
            } else {
                val hostname = connectAddress.toByteArray(StandardCharsets.US_ASCII)
                if (hostname.size > 255) error("Host")
                output.write(byteArrayOf(5, 1, 0, 3, hostname.size.toByte()))
                output.write(hostname)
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

    private fun isIpLiteral(host: String): Boolean = isIpv4(host) || host.contains(':')

    private fun isIpv4(value: String): Boolean = parseIpv4(value) != null

    private fun parseIpv4(value: String): ByteArray? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        if (numbers.any { it !in 0..255 }) return null
        return ByteArray(4) { numbers[it].toByte() }
    }

    private fun exact(input: java.io.InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size); var offset = 0
        while (offset < size) { val n = input.read(bytes, offset, size - offset); if (n < 0) throw java.io.EOFException(); offset += n }
        return bytes
    }
}
